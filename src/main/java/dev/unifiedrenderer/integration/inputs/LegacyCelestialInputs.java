package dev.unifiedrenderer.integration.inputs;

import com.mojang.math.Axis;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.MinecraftFrameInputs.Snapshot;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Explicit current-frame degree inputs, never inferred from rounded native radian fields. */
public final class LegacyCelestialInputs {
    private static final Map<String,String> TYPES=Map.of("sunAngle","float","shadowAngle","float",
            "sunPosition","vec3","moonPosition","vec3","shadowLightPosition","vec3","endFlashPosition","vec3");
    private LegacyCelestialInputs() { }
    public static Map<String,String> supportedTypes() { return TYPES; }
    /** Caller supplies actual current environment probe degrees at the verified render interpolation. */
    public record Degrees(float sun,float moon,float sunPathRotation) {
        public Degrees {
            if(!Float.isFinite(sun)||!Float.isFinite(moon)||!Float.isFinite(sunPathRotation))
                throw new IllegalArgumentException("Actual celestial degree inputs must be finite");
        }
    }
    /** Actual EndFlashState angle getters, without interpolation or an intensity-based direction guess. */
    public record EndFlash(float xAngle,float yAngle) {
        public EndFlash {if(!Float.isFinite(xAngle)||!Float.isFinite(yAngle))throw new IllegalArgumentException("Actual End flash angles must be finite");}
    }
    /** Empty flash means the actual level returned no EndFlashState; the observed view-space result is ZERO. */
    public record EndContext(boolean shadows,Optional<EndFlash> flash) {
        public EndContext {Objects.requireNonNull(flash);}
    }
    public static final class Frame {
        private final Snapshot source;
        private final Map<String,UniformBlockWriter.Value> values;
        private Frame(Snapshot source,Map<String,UniformBlockWriter.Value> values) {
            this.source=source;this.values=Map.copyOf(values);
        }
        public Map<String,UniformBlockWriter.Value> valuesFor(Snapshot snapshot) {
            if(source!=snapshot) throw new IllegalArgumentException("Celestial values belong to a different native snapshot");
            return values;
        }
    }
    public static Frame capture(Snapshot snapshot,Degrees degrees) {
        return capture(snapshot,degrees,0,Optional.empty());
    }
    /** Native adapter passes the original view-matrix properties and actual End policy/state for this frame. */
    public static Frame capture(Snapshot snapshot,Degrees degrees,int actualViewProperties,Optional<EndContext> endContext) {
        Objects.requireNonNull(snapshot,"snapshot");Objects.requireNonNull(degrees,"degrees");
        Objects.requireNonNull(endContext,"actual End context");
        float wrappedSun=wrapped(degrees.sun()),wrappedMoon=wrapped(degrees.moon());
        boolean day=wrappedSun<180;
        var sun=position(snapshot,actualViewProperties,degrees.sunPathRotation(),degrees.sun());
        var moon=position(snapshot,actualViewProperties,degrees.sunPathRotation(),degrees.moon());
        var values=new LinkedHashMap<String,UniformBlockWriter.Value>();
        values.put("sunAngle",UniformBlockWriter.floats(wrappedSun/360));
        values.put("shadowAngle",UniformBlockWriter.floats((day?wrappedSun:wrappedMoon)/360));
        values.put("sunPosition",sun);values.put("moonPosition",moon);
        if(snapshot.dimension().equals("minecraft:the_end")){
            if(endContext.isPresent()){
                var actual=endContext.orElseThrow();var flash=flashPosition(snapshot,actualViewProperties,actual.flash());
                values.put("endFlashPosition",flash);values.put("shadowLightPosition",actual.shadows()?flash:day?sun:moon);
            }
        }else{
            if(endContext.isPresent())throw new IllegalArgumentException("End flash state supplied for another actual dimension");
            values.put("endFlashPosition",UniformBlockWriter.floats(0,0,0));
            values.put("shadowLightPosition",day?sun:moon);
        }
        return new Frame(snapshot,values);
    }
    private static float wrapped(float degrees) {
        float angle=degrees+90;
        if(angle<0)angle+=360;else if(angle>360)angle-=360;
        if(!Float.isFinite(angle))throw new IllegalArgumentException("Legacy celestial angle overflow");
        return angle;
    }
    /** The directional caster volume uses world-space light, independent of the player view. */
    public static Vector3f shadowWorldDirection(Degrees degrees, Optional<EndContext> end) {
        Vector4f light;
        if (end.filter(EndContext::shadows).isPresent()) {
            EndFlash flash = end.orElseThrow().flash().orElseThrow(
                    () -> new IllegalArgumentException("End shadow culling requires the active flash orientation"));
            light = rotateFlash(new Matrix4f(), flash).transform(new Vector4f(0, 100, 0, 0));
        } else {
            float lightAngle = wrapped(degrees.sun()) < 180 ? degrees.sun() : degrees.moon();
            light = rotateCelestial(new Matrix4f(), degrees.sunPathRotation(), lightAngle)
                    .transform(new Vector4f(0, 100, 0, 0));
        }
        return new Vector3f(light.x, light.y, light.z).normalize();
    }

    private static UniformBlockWriter.FloatValue position(Snapshot source,int properties,float path,float degrees) {
        Matrix4f transform=rotateCelestial(new Matrix4f().set(source.viewRotation()).assume(properties), path, degrees);
        Vector4f point=transform.transform(new Vector4f(0,100,0,1));
        if(!Float.isFinite(point.x)||!Float.isFinite(point.y)||!Float.isFinite(point.z)||!Float.isFinite(point.w))
            throw new IllegalArgumentException("Legacy celestial transform is not finite");
        return UniformBlockWriter.floats(point.x,point.y,point.z);
    }
    private static UniformBlockWriter.FloatValue flashPosition(Snapshot source,int properties,Optional<EndFlash> flash){
        if(flash.isEmpty())return UniformBlockWriter.floats(0,0,0);
        var transform=rotateFlash(new Matrix4f().set(source.viewRotation()).assume(properties), flash.orElseThrow());
        // w=0 is the inspected End direction contract; unlike sun/moon it never gains a translation.
        var point=transform.transform(new Vector4f(0,100,0,0));
        if(!Float.isFinite(point.x)||!Float.isFinite(point.y)||!Float.isFinite(point.z)||!Float.isFinite(point.w))throw new IllegalArgumentException("Actual End flash direction is not finite");
        return UniformBlockWriter.floats(point.x,point.y,point.z);
    }

    private static Matrix4f rotateCelestial(Matrix4f base, float path, float degrees) {
        return base.rotate(Axis.YP.rotationDegrees(-90)).rotate(Axis.ZP.rotationDegrees(path))
                .rotate(Axis.XP.rotationDegrees(degrees));
    }

    private static Matrix4f rotateFlash(Matrix4f base, EndFlash flash) {
        return base.rotate(Axis.YP.rotationDegrees(180f - flash.yAngle())).rotate(Axis.XP.rotationDegrees(-90f - flash.xAngle()));
    }
}
