package dev.unifiedrenderer.integration.inputs;

import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.MinecraftFrameInputs.Snapshot;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import com.mojang.math.Axis;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Original adapter for verified Iris camera/matrix meanings; owns no game or GPU state. */
public final class LegacyCameraInputs {
    private static final Map<String,String> TYPES = types();
    private LegacyCameraInputs() { }
    public static Map<String,String> supportedTypes() { return TYPES; }
    private static Map<String,String> types() {
        var types = new LinkedHashMap<String,String>();
        for (String name : new String[]{"gbufferProjection","gbufferProjectionInverse","gbufferModelView",
                "gbufferModelViewInverse","gbufferPreviousProjection","gbufferPreviousModelView"}) types.put(name,"mat4");
        types.put("cameraPosition","vec3"); types.put("previousCameraPosition","vec3");
        types.put("near","float"); types.put("far","float"); types.put("upPosition","vec3");
        return Collections.unmodifiableMap(types);
    }

    /** Values are authorized for precisely this detached native snapshot, never a later frame. */
    public static final class Frame {
        private final Snapshot source;
        private final Map<String,UniformBlockWriter.Value> values;
        private final double shiftX,shiftZ;
        private Frame(Snapshot source,Map<String,UniformBlockWriter.Value> values,double shiftX,double shiftZ) {
            this.source=source; this.values=Map.copyOf(values); this.shiftX=shiftX; this.shiftZ=shiftZ;
        }
        public long frameSequence() { return source.frameSequence(); }
        public long worldEpoch() { return source.worldEpoch(); }
        public double shiftX() { return shiftX; }
        public double shiftZ() { return shiftZ; }
        public boolean hasPreviousCamera() { return values.containsKey("previousCameraPosition"); }
        public Map<String,UniformBlockWriter.Value> valuesFor(Snapshot snapshot) {
            if (source != snapshot) throw new IllegalArgumentException("Legacy values belong to a different native snapshot");
            return values;
        }
    }

    /**
     * Render-thread style confinement, independent of Minecraft static state for CPU verification.
     * Feed each native frame exactly once. The source decides how far back its previous frame may lie; one this
     * tracker did not see resets origin/history.
     */
    public static final class Tracker {
        private final Thread owner=Thread.currentThread();
        private Snapshot previous;
        private Frame last;
        private int lastDistance,lastProperties;
        private boolean lastPropertiesKnown;
        private double shiftX,shiftZ;
        /** Generic CPU path without source JOML property metadata; no exact reference-inverse rounding claim. */
        public Frame capture(Snapshot frame,int effectiveRenderDistanceChunks) {
            return captureInternal(frame,effectiveRenderDistanceChunks,0,false);
        }
        /** Production path: pass actual native metadata from MinecraftFrameInputs.projectionProperties(frame). */
        public Frame capture(Snapshot frame,int effectiveRenderDistanceChunks,int nativeProjectionProperties) {
            return captureInternal(frame,effectiveRenderDistanceChunks,nativeProjectionProperties,true);
        }
        private Frame captureInternal(Snapshot frame,int effectiveRenderDistanceChunks,int nativeProjectionProperties,boolean propertiesKnown) {
            checkThread(); Objects.requireNonNull(frame,"frame");
            if (effectiveRenderDistanceChunks < 1 || effectiveRenderDistanceChunks > 4096)
                throw new IllegalArgumentException("Actual effective render distance must be 1..4096 chunks");
            if (!frame.reversedZ()) throw new IllegalArgumentException("Verified legacy conversion requires native reversed-Z");
            validateProperties(frame.projection(),nativeProjectionProperties);
            if (previous != null && frame.frameSequence() <= previous.frameSequence()) {
                if (frame == previous && effectiveRenderDistanceChunks == lastDistance
                        && propertiesKnown == lastPropertiesKnown && nativeProjectionProperties == lastProperties) return last;
                throw new IllegalArgumentException("Legacy tracker cannot replay or reorder snapshots");
            }
            boolean contiguous = previous != null && frame.previous().isPresent()
                    && frame.zeroToOneDepth()==previous.zeroToOneDepth() && frame.dimension().equals(previous.dimension())
                    && frame.previous().orElseThrow().frameSequence()==previous.frameSequence();
            if (contiguous) {
                var nativePrevious=frame.previous().orElseThrow();
                if (Double.compare(nativePrevious.cameraX(),previous.cameraX())!=0
                        || Double.compare(nativePrevious.cameraY(),previous.cameraY())!=0
                        || Double.compare(nativePrevious.cameraZ(),previous.cameraZ())!=0
                        || !Arrays.equals(nativePrevious.projection(),previous.projection())
                        || !Arrays.equals(nativePrevious.viewRotation(),previous.viewRotation()))
                    throw new IllegalArgumentException("Native previous data differs from the tracked preceding frame");
            }
            double nextShiftX=contiguous?shiftX:0, nextShiftZ=contiguous?shiftZ:0;
            double currentX=frame.cameraX()+nextShiftX, currentZ=frame.cameraZ()+nextShiftZ;
            double previousX=contiguous?previous.cameraX()+nextShiftX:0;
            double previousZ=contiguous?previous.cameraZ()+nextShiftZ:0;
            double changeX=originAdjustment(currentX,previousX),changeZ=originAdjustment(currentZ,previousZ);
            nextShiftX+=changeX;nextShiftZ+=changeZ;
            currentX+=changeX;currentZ+=changeZ;previousX+=changeX;previousZ+=changeZ;
            float[] projection=undoReversedZ(frame.projection(),frame.zeroToOneDepth());
            float[] view=frame.viewRotation();
            var values=new LinkedHashMap<String,UniformBlockWriter.Value>();
            values.put("gbufferProjection",UniformBlockWriter.floats(projection));
            values.put("gbufferProjectionInverse",UniformBlockWriter.floats(projectionInverse(frame.projection(),frame.zeroToOneDepth(),nativeProjectionProperties)));
            values.put("gbufferModelView",UniformBlockWriter.floats(view));
            values.put("gbufferModelViewInverse",UniformBlockWriter.floats(frame.inverseViewRotation()));
            // No current-matrix or zero fallback for absent actual native previous-frame inputs.
            if (contiguous) frame.previous().ifPresent(p -> {
                values.put("gbufferPreviousProjection",UniformBlockWriter.floats(undoReversedZ(p.projection(),frame.zeroToOneDepth())));
                values.put("gbufferPreviousModelView",UniformBlockWriter.floats(p.viewRotation()));
            });
            values.put("cameraPosition",vector(currentX,frame.cameraY(),currentZ));
            if (contiguous) values.put("previousCameraPosition",vector(previousX,previous.cameraY(),previousZ));
            values.put("near",UniformBlockWriter.floats(0.05f));
            values.put("far",UniformBlockWriter.floats(effectiveRenderDistanceChunks*16f));
            // Retain the verified quaternion rotation operation, including its float-rounding behavior.
            Vector4f up=new Matrix4f().set(view).rotate(Axis.YP.rotationDegrees(-90))
                    .transform(new Vector4f(0,100,0,0));
            values.put("upPosition",UniformBlockWriter.floats(up.x,up.y,up.z));
            Frame result=new Frame(frame,values,nextShiftX,nextShiftZ);
            previous=frame;last=result;lastDistance=effectiveRenderDistanceChunks;
            lastProperties=nativeProjectionProperties;lastPropertiesKnown=propertiesKnown;
            shiftX=nextShiftX;shiftZ=nextShiftZ;
            return result;
        }
        public void reset() { checkThread();previous=null;last=null;shiftX=0;shiftZ=0;lastDistance=0;lastProperties=0;lastPropertiesKnown=false; }
        private void checkThread() {
            if (Thread.currentThread()!=owner) throw new IllegalStateException("Legacy camera tracker is thread confined");
        }
    }
    static double originAdjustment(double current,double previous) {
        return Math.abs(current)>30_000 || Math.abs(current-previous)>1_000 ? -(current-current%30_000) : 0;
    }

    /** The pack expects the first live bolt relative to the unshifted camera, sampled once per game tick. */
    public record Lightning(long worldEpoch, long tick, double cameraX, double cameraY, double cameraZ,
                            double x, double y, double z, boolean active) {
        public Lightning {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Double.isFinite(cameraX) || !Double.isFinite(cameraY) || !Double.isFinite(cameraZ))
                throw new IllegalArgumentException("Nonfinite lightning coordinates");
        }
        public boolean current(long epoch, long gameTime) {
            return epoch == worldEpoch && tick == gameTime;
        }
        public UniformBlockWriter.FloatValue uniform() {
            if (!active) return UniformBlockWriter.floats(0, 0, 0, 0);
            return UniformBlockWriter.floats((float)(x - cameraX), (float)(y - cameraY), (float)(z - cameraZ), 1);
        }
    }

    /** Iris takes each fraction from the double camera coordinate before converting it to a float. */
    public static UniformBlockWriter.FloatValue cameraFractions(double x,double y,double z) {
        return UniformBlockWriter.floats(cameraFraction(x),cameraFraction(y),cameraFraction(z));
    }

    private static float cameraFraction(double coordinate) {
        if (!Double.isFinite(coordinate)) throw new IllegalArgumentException("Nonfinite camera fraction input");
        return (float)(coordinate-Math.floor(coordinate));
    }
    /** Convert native reversed depth to forward OpenGL [-1,+1] clip depth, preserving X,Y,W. */
    public static float[] undoReversedZ(float[] nativeProjection,boolean zeroToOne) {
        float[] matrix=matrix(nativeProjection);
        for(int column=0;column<4;column++) {
            int z=column*4+2,w=column*4+3;
            matrix[z]=zeroToOne?matrix[w]-2*matrix[z]:-matrix[z];
        }
        return matrix(matrix);
    }
    /** Preserve the original native property flags and the verified depth-row setter operations. */
    public static float[] projectionInverse(float[] nativeProjection,boolean zeroToOne,int nativeProperties) {
        float[] original=matrix(nativeProjection);
        validateProperties(original,nativeProperties);
        float[] converted=undoReversedZ(original,zeroToOne);
        Matrix4f value=new Matrix4f().set(original).assume(nativeProperties);
        value.m02(converted[2]).m12(converted[6]).m22(converted[10]).m32(converted[14]);
        float determinant=value.determinant();
        if(!Float.isFinite(determinant)||determinant==0)throw new IllegalArgumentException("Legacy projection is singular");
        return matrix(value.invert().get(new float[16]));
    }
    private static void validateProperties(float[] matrix,int properties) {
        if((properties&~31)!=0)throw new IllegalArgumentException("Unknown native JOML property bits");
        if((properties&1)!=0) {
            for(int index:new int[]{1,2,3,4,6,7,8,9,12,13,15})
                if(matrix[index]!=0)throw new IllegalArgumentException("Native perspective metadata contradicts matrix shape");
            if(Math.abs(matrix[11])!=1)throw new IllegalArgumentException("Native perspective metadata lacks perspective W");
        }
        if((properties&2)!=0 && (matrix[3]!=0||matrix[7]!=0||matrix[11]!=0||matrix[15]!=1))
            throw new IllegalArgumentException("Native affine metadata contradicts matrix shape");
        if((properties&4)!=0)for(int i=0;i<16;i++)
            if(matrix[i]!=(i%5==0?1:0))throw new IllegalArgumentException("Native identity metadata contradicts matrix");
        if((properties&8)!=0) {
            if(matrix[3]!=0||matrix[7]!=0||matrix[11]!=0||matrix[15]!=1)throw new IllegalArgumentException("Native translation metadata is not affine");
            for(int column=0;column<3;column++)for(int row=0;row<3;row++)
                if(matrix[column*4+row]!=(column==row?1:0))throw new IllegalArgumentException("Native translation metadata contradicts rotation");
        }
        if((properties&16)!=0) {
            if(matrix[3]!=0||matrix[7]!=0||matrix[11]!=0||matrix[15]!=1)throw new IllegalArgumentException("Native orthonormal metadata is not affine");
            for(int a=0;a<3;a++)for(int b=0;b<3;b++) {
                double dot=0;for(int row=0;row<3;row++)dot+=(double)matrix[a*4+row]*matrix[b*4+row];
                if(Math.abs(dot-(a==b?1:0))>0.0001)throw new IllegalArgumentException("Native orthonormal metadata contradicts basis");
            }
        }
    }
    private static float[] inverse(float[] matrix) {
        Matrix4f value=new Matrix4f().set(matrix);
        float determinant=value.determinant();
        if (!Float.isFinite(determinant) || determinant==0) throw new IllegalArgumentException("Legacy input matrix is singular");
        return matrix(value.invert().get(new float[16]));
    }
    private static float[] matrix(float[] matrix) {
        Objects.requireNonNull(matrix,"matrix");
        if(matrix.length!=16) throw new IllegalArgumentException("Matrix requires sixteen column-major components");
        float[] copy=matrix.clone();for(float value:copy) if(!Float.isFinite(value))
            throw new IllegalArgumentException("Matrix components must be finite");
        return copy;
    }
    private static UniformBlockWriter.FloatValue vector(double x,double y,double z) {
        float a=(float)x,b=(float)y,c=(float)z;
        if(!Float.isFinite(a)||!Float.isFinite(b)||!Float.isFinite(c)) throw new IllegalArgumentException("Camera cannot narrow to finite float32");
        return UniformBlockWriter.floats(a,b,c);
    }
}
