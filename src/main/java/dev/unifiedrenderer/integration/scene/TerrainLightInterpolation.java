package dev.unifiedrenderer.integration.scene;

import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import java.util.*;

/**
 * Original detached terrain lighting evaluator. Corner topology, emissive/zero-light handling,
 * interpolation rounding and enhanced normal weighting follow the inspected26.3 reference ABI.
 * No native prepared color/AO is used as a substitute. This class owns no world or GPU object.
 */
public final class TerrainLightInterpolation {
    public record Point(float x,float y,float z,int accurateNormal){
        public Point {finite(x,y,z);}
        float axis(int i){return i==0?x:i==1?y:z;}
    }
    public record Quad(List<Point> vertices,Direction lightFace,Optional<Direction> cullFace,
                       Optional<Direction> shadeOverride,boolean enhanced,int faceNormal){
        public Quad {vertices=List.copyOf(vertices);if(vertices.size()!=4)throw new IllegalArgumentException("Four actual ordered model vertices required");Objects.requireNonNull(lightFace);Objects.requireNonNull(cullFace);Objects.requireNonNull(shadeOverride);}
        public int flags(){return geometryFlags(vertices,lightFace);}
    }
    public record LitVertex(float brightness,int lightCoords){public LitVertex {finite(brightness);}}
    public record Result(List<LitVertex> vertices){public Result {vertices=List.copyOf(vertices);if(vertices.size()!=4)throw new IllegalArgumentException("Four completed lighting vertices required");}}
    /** Raw levels remain distinct from emission; solid nonemissive cells have an actual zero cache value. */
    public record Cell(float ao,int block,int sky,int emission,boolean emissive,boolean opaque,boolean solid,boolean full){
        public Cell {finite(ao);if(ao<0||ao>1||block<0||block>15||sky<0||sky>15||emission<0||emission>15)throw new IllegalArgumentException("Invalid detached light cell");}
        public int light(){return Math.max(block,emission)<<4|sky<<20;}
        public int referenceWord(){return block|sky<<4|emission<<8|((int)(ao*4096)&65535)<<12|(emissive?1<<28:0)|(opaque?1<<29:0)|(solid?1<<30:0)|(full?1<<31:0);}
    }
    private static final Direction[][] EDGES={
            {Direction.WEST,Direction.EAST,Direction.NORTH,Direction.SOUTH},
            {Direction.EAST,Direction.WEST,Direction.NORTH,Direction.SOUTH},
            {Direction.UP,Direction.DOWN,Direction.EAST,Direction.WEST},
            {Direction.WEST,Direction.EAST,Direction.DOWN,Direction.UP},
            {Direction.UP,Direction.DOWN,Direction.NORTH,Direction.SOUTH},
            {Direction.DOWN,Direction.UP,Direction.NORTH,Direction.SOUTH}};
    private static final int[][] REMAP={{0,1,2,3},{2,3,0,1},{1,2,3,0},{0,1,2,3},{1,2,3,0},{3,0,1,2}};
    private TerrainLightInterpolation(){}

    public static Cell cell(GameTerrainLightSamples.Sample sample,float actualAoStrength){
        Objects.requireNonNull(sample);int block,sky;
        if(sample.solidRender()&&sample.lightEmission()==0){block=0;sky=0;}
        else if(sample.emissiveRendering()){block=sample.rawBlockBrightness();sky=sample.rawSkyBrightness();}
        else {block=sample.lightCoords()>>>4&15;sky=sample.lightCoords()>>>20&15;}
        return new Cell(LegacyTerrainLighting.sampleAo(sample.shadeBrightness(),actualAoStrength),block,sky,sample.lightEmission(),sample.emissiveRendering(),!sample.lightPermeable(),sample.solidRender(),sample.collisionFullBlock());
    }
    /** Evaluates the quads of one actual block neighborhood at a time. A section moves the same evaluator from block to block. */
    public static final class Evaluator {
        /** The six directions beside the block, then inside it; {@code known} has a bit for each that belongs to the current block. */
        private final Face[] faces=new Face[12];private int known;
        private final Face between=new Face();private final Cell[] sides=new Cell[4];
        /** The four corners of the face at hand, and what the light makes of them. */
        private final float[] x=new float[4],y=new float[4],z=new float[4],weights=new float[4];
        final float[] brightness=new float[4];final int[] light=new int[4];
        private GameTerrainLightSamples.Field source;private final float strength;
        private GameTerrainLightSamples.CardinalBrightness cardinal;
        public Evaluator(GameTerrainLightSamples.Field actual,float actualAoStrength){
            strength=actualAoStrength;move(actual);
        }
        /** The quads that follow belong to {@code actual}. */
        void move(GameTerrainLightSamples.Field actual){
            if(actual==source)return;
            source=Objects.requireNonNull(actual);cardinal=actual.cardinalBrightness();known=0;
        }
        public void requireSource(GameTerrainLightSamples.Field actual,float actualStrength){
            if(actual!=source||Float.floatToRawIntBits(actualStrength)!=Float.floatToRawIntBits(strength))throw new IllegalArgumentException("Lighting evaluator belongs to another actual neighborhood or AO strength");
        }
        public Result evaluate(Quad quad,boolean smooth){
            return evaluate(quad,smooth,quad.flags(),false);
        }
        /** Fluid geometry uses the observed explicit0/6 flags, not block geometry classification. */
        public Result evaluateFluid(Quad quad,boolean smooth){
            if(quad.cullFace().isPresent()||quad.enhanced()||!quad.shadeOverride().equals(Optional.of(Direction.UP)))
                throw new IllegalArgumentException("Actual fluid lighting requires null cull, standard normals and UP shade policy");
            return evaluate(quad,smooth,fluidFlags(quad.lightFace()),true);
        }
        private Result evaluate(Quad quad,boolean smooth,int flags,boolean fluid){
            for(int i=0;i<4;i++){
                var point=quad.vertices().get(i);corner(i,point.x,point.y,point.z);
                if(quad.enhanced()&&point.accurateNormal!=quad.vertices().getFirst().accurateNormal)throw new IllegalArgumentException("The corners of a face share its normal");
            }
            light(quad.lightFace(),quad.cullFace().orElse(null),quad.shadeOverride().orElse(null),quad.enhanced(),
                    quad.vertices().getFirst().accurateNormal,quad.faceNormal(),smooth,flags,fluid);
            return new Result(List.of(new LitVertex(brightness[0],light[0]),new LitVertex(brightness[1],light[1]),
                    new LitVertex(brightness[2],light[2]),new LitVertex(brightness[3],light[3])));
        }
        void corner(int index,float x,float y,float z){finite(x,y,z);this.x[index]=x;this.y[index]=y;this.z[index]=z;}
        /** The normal of the face whose corners were set. */
        int normal(){return faceNormal(x,y,z);}
        /** Lights a face of a block whose corners were set, into {@link #brightness} and {@link #light}. */
        void block(Direction face,Direction cull,Direction shade,boolean enhanced,int normal,boolean smooth){
            light(face,cull,shade,enhanced,normal,normal,smooth,geometryFlags(x,y,z,face),false);
        }
        /** The same for a fluid. */
        void fluid(Direction face,boolean smooth){light(face,null,Direction.UP,false,0,0,smooth,fluidFlags(face),true);}
        private static int fluidFlags(Direction face){return face.getAxis()==Direction.Axis.Y?0:6;}
        private void light(Direction face,Direction cull,Direction shadeOverride,boolean enhanced,int accurateNormal,int normal,boolean smooth,int flags,boolean fluid){
            boolean aligned=(flags&4)!=0||((flags&2)!=0&&at(0,0,0).full());
            if(!smooth){
                Cell center=at(0,0,0);int light;float brightness;
                if(cull!=null||aligned){
                    Direction offset=cull!=null?cull:face;Cell adjacent=at(offset.getStepX(),offset.getStepY(),offset.getStepZ());
                    light=center.emissive()?0x00f000f0:Math.max(adjacent.block(),center.emission())<<4|adjacent.sky()<<20;
                    brightness=brightness(face,shadeOverride);
                }else{
                    light=center.emissive()?0x00f000f0:center.light();
                    brightness=enhanced&&shadeOverride==null?normalShade(normal):brightness(face,shadeOverride);
                }
                if(fluid){
                    int centerLight=center.emissive()?0x00f000f0:center.light();Cell above=at(0,1,0);
                    int aboveLight=above.emissive()?0x00f000f0:above.light();
                    light=Math.max(centerLight&255,aboveLight&255)|Math.max(centerLight&0xff0000,aboveLight&0xff0000);
                }
                for(int i=0;i<4;i++)lit(i,brightness,light);
            }else if(aligned&&(flags&1)==0){
                Face outside=face(face,true);int[] remap=REMAP[face.ordinal()];float shade=brightness(face,shadeOverride);
                for(int i=0;i<4;i++){int corner=remap[i];lit(i,outside.ao[corner]*shade,outside.light[corner]);}
            }else if((flags&2)==0&&enhanced){
                for(int i=0;i<4;i++)irregular(i,accurateNormal,shadeOverride);
            }else{
                for(int i=0;i<4;i++){
                    float px=clamp(x[i]),py=clamp(y[i]),pz=clamp(z[i]);
                    weights(face,px,py,pz,weights);float depth=depth(face,px,py,pz);
                    float ao,block,sky;
                    if(aligned||Mth.equal(depth,0)||Mth.equal(depth,1)){
                        Face selected=face(face,aligned||Mth.equal(depth,0));
                        ao=sum(selected.ao,weights);block=sum(selected.block,weights);sky=sum(selected.sky,weights);
                    }else{
                        Face inside=face(face,false),outside=face(face,true);float outer=1-depth;
                        ao=sum(inside.ao,weights)*depth+sum(outside.ao,weights)*outer;
                        block=sum(inside.block,weights)*depth+sum(outside.block,weights)*outer;
                        sky=sum(inside.sky,weights)*depth+sum(outside.sky,weights)*outer;
                    }
                    lit(i,ao*brightness(face,shadeOverride),pack(sky,block,255));
                }
            }
        }
        private void lit(int index,float brightness,int light){finite(brightness);this.brightness[index]=brightness;this.light[index]=light;}
        private void irregular(int index,int accurateNormal,Direction override){
            float px=x[index],py=y[index],pz=z[index];
            float shade=0,sky=0,block=0,maxShade=0,maxSky=0,maxBlock=0;
            for(int axis=0;axis<3;axis++){
                float n=(byte)(accurateNormal>>>(8*axis))*(1f/127f);if(Mth.equal(0,n))continue;
                Direction direction=axis==0?(n>0?Direction.EAST:Direction.WEST):axis==1?(n>0?Direction.UP:Direction.DOWN):(n>0?Direction.SOUTH:Direction.NORTH);
                Face sample=inset(direction,px,py,pz);weights(direction,px,py,pz,weights);float[] w=weights;float factor=n*n;
                float a=sum(sample.ao,w)*brightness(direction,override),s=sum(sample.sky,w),b=sum(sample.block,w);
                shade+=factor*a;sky+=factor*s;block+=factor*b;
                if(axis==0){maxShade=a;maxSky=s;maxBlock=b;}else{maxShade=Math.max(maxShade,a);maxSky=Math.max(maxSky,s);maxBlock=Math.max(maxBlock,b);}
            }
            lit(index,(shade+maxShade)*.5f,pack((sky+maxSky)*.5f,(block+maxBlock)*.5f,240));
        }
        private Face inset(Direction direction,float px,float py,float pz){
            float d=depth(direction,px,py,pz);if(Mth.equal(d,0))return face(direction,true);if(Mth.equal(d,1))return face(direction,false);
            Face outside=face(direction,true),inside=face(direction,false),result=between;float outer=1-d;
            for(int i=0;i<4;i++){
                result.ao[i]=outside.ao[i]*outer+inside.ao[i]*d;
                // This truncation happens before the later corner weights in the enhanced path.
                result.block[i]=(int)(outside.block[i]*outer+inside.block[i]*d);result.sky[i]=(int)(outside.sky[i]*outer+inside.sky[i]*d);
            }
            return result;
        }
        private float normalShade(int normal){
            float numerator=0,denominator=0;
            for(int axis=0;axis<3;axis++){
                float n=(byte)(normal>>>(8*axis))*(1f/127f);if(n==0)continue;
                Direction d=axis==0?(n>0?Direction.EAST:Direction.WEST):axis==1?(n>0?Direction.UP:Direction.DOWN):(n>0?Direction.SOUTH:Direction.NORTH);
                float weight=n>0?n:-n;numerator+=weight*cardinal.byFace(d);denominator+=weight;
            }
            if(denominator==0)throw new IllegalArgumentException("Actual enhanced flat face normal is undefined");return numerator/denominator;
        }
        private float brightness(Direction face,Direction override){return cardinal.byFace(override!=null?override:face);}
        private Cell at(int x,int y,int z){return source.sample(x,y,z).cell(strength);}
        private Face face(Direction direction,boolean outside){
            int index=direction.ordinal()+(outside?0:6);if((known&1<<index)!=0)return faces[index];
            int x=outside?direction.getStepX():0,y=outside?direction.getStepY():0,z=outside?direction.getStepZ():0;
            Cell center=at(x,y,z),centerLight=outside&&center.solid()?at(0,0,0):center;
            Direction[] edge=EDGES[direction.ordinal()];
            for(int i=0;i<4;i++)sides[i]=at(x+edge[i].getStepX(),y+edge[i].getStepY(),z+edge[i].getStepZ());
            Face result=faces[index]!=null?faces[index]:(faces[index]=new Face());
            for(int corner=0;corner<4;corner++){
                int first=corner==0||corner==3?3:2,second=corner<2?0:1;
                Cell a=sides[first],b=sides[second],diagonal;
                if(a.opaque()&&b.opaque())diagonal=b;
                else diagonal=at(x+edge[first].getStepX()+edge[second].getStepX(),y+edge[first].getStepY()+edge[second].getStepY(),z+edge[first].getStepZ()+edge[second].getStepZ());
                result.ao[corner]=(a.ao()+b.ao()+diagonal.ao()+center.ao())*.25f;
                int light=cornerLight(a,b,diagonal,centerLight);result.light[corner]=light;result.block[corner]=light&255;result.sky[corner]=light>>>16&255;
            }
            known|=1<<index;return result;
        }
    }
    private static final class Face {final float[] ao=new float[4],block=new float[4],sky=new float[4];final int[] light=new int[4];}
    static int cornerLight(Cell a,Cell b,Cell diagonal,Cell center){
        int first=a.light(),second=b.light(),third=diagonal.light(),fourth=center.light();
        int minBlock=minNonZero(minNonZero(minNonZero(minNonZero(0,first&255),second&255),third&255),fourth&255);
        int minSky=minNonZero(minNonZero(minNonZero(minNonZero(0,first&0xff0000),second&0xff0000),third&0xff0000),fourth&0xff0000);
        int sum=raised(a,first,minBlock,minSky)+raised(b,second,minBlock,minSky)+raised(diagonal,third,minBlock,minSky)+raised(center,fourth,minBlock,minSky);
        return sum>>2&0xff00ff;
    }
    private static int raised(Cell cell,int light,int minBlock,int minSky){
        return Math.max(light&0xff0000,minSky)|(cell.emissive()?240:Math.max(light&255,minBlock));
    }
    private static int minNonZero(int a,int b){return a==0?b:b==0?a:Math.min(a,b);}
    private static int pack(float sky,float block,int mask){return ((int)sky&mask)<<16|((int)block&mask);}
    private static float sum(float[] values,float[] weights){return ((values[0]*weights[0]+values[1]*weights[1])+values[2]*weights[2])+values[3]*weights[3];}
    private static float clamp(float v){return v<0?0:v>1?1:v;}
    static float depth(Direction face,float x,float y,float z){return switch(face){case DOWN->clamp(y);case UP->clamp(1-y);case NORTH->clamp(z);case SOUTH->clamp(1-z);case WEST->clamp(x);case EAST->clamp(1-x);};}
    static void weights(Direction face,float x,float y,float z,float[] into){
        float a,b;
        switch(face){
            case DOWN->{a=clamp(1-x);b=clamp(z);}case UP->{a=clamp(x);b=clamp(z);}
            case NORTH->{a=clamp(y);b=clamp(1-x);}case SOUTH->{a=clamp(1-x);b=clamp(y);}
            case WEST->{a=clamp(y);b=clamp(z);}case EAST->{a=clamp(1-y);b=clamp(z);}
            default->throw new AssertionError(face);
        }
        into[0]=a*b;into[1]=a*(1-b);into[2]=(1-a)*(1-b);into[3]=(1-a)*b;
    }
    public static int geometryFlags(List<Point> actual,Direction face){
        if(actual.size()!=4)throw new IllegalArgumentException("Four actual model vertices required");
        return geometryFlags(axis(actual,0),axis(actual,1),axis(actual,2),face);
    }
    private static float[] axis(List<Point> points,int axis){return new float[]{points.get(0).axis(axis),points.get(1).axis(axis),points.get(2).axis(axis),points.get(3).axis(axis)};}
    private static float least(float[] corners){return Math.min(Math.min(Math.min(Math.min(32,corners[0]),corners[1]),corners[2]),corners[3]);}
    private static float greatest(float[] corners){return Math.max(Math.max(Math.max(Math.max(-32,corners[0]),corners[1]),corners[2]),corners[3]);}
    private static boolean partial(float[] corners){return !(least(corners)<.0001f&&greatest(corners)>.9999f);}
    static int geometryFlags(float[] x,float[] y,float[] z,Direction face){
        Objects.requireNonNull(face);var axis=face.getAxis();
        float[] across=axis==Direction.Axis.X?x:axis==Direction.Axis.Y?y:z;
        boolean partial=across!=x&&partial(x)||across!=y&&partial(y)||across!=z&&partial(z);
        float min=least(across),max=greatest(across);
        boolean parallel=min==max;boolean positive=face==Direction.UP||face==Direction.SOUTH||face==Direction.EAST;
        boolean aligned=parallel&&(positive?max>.9999f:min<.0001f);
        return (partial?1:0)|(parallel?2:0)|(aligned?4:0);
    }
    /** Lighting uses the reference scalar sqrt/divide normal, independently of the tangent encoder. */
    public static int faceNormal(List<Point> actual){
        if(actual.size()!=4)throw new IllegalArgumentException("Four actual model vertices required");
        return faceNormal(axis(actual,0),axis(actual,1),axis(actual,2));
    }
    static int faceNormal(float[] px,float[] py,float[] pz){
        float ax=px[2]-px[0],ay=py[2]-py[0],az=pz[2]-pz[0],bx=px[3]-px[1],by=py[3]-py[1],bz=pz[3]-pz[1];
        float x=ay*bz-az*by,y=az*bx-ax*bz,z=ax*by-ay*bx;
        float length=(float)Math.sqrt((x*x+y*y)+z*z);
        if(length!=0&&length!=1){x/=length;y/=length;z/=length;}
        return norm8(x)|norm8(y)<<8|norm8(z)<<16;
    }
    private static int norm8(float value){return (int)(Math.max(-1,Math.min(1,value))*127)&255;}
    private static void finite(float value){if(!Float.isFinite(value))throw new IllegalArgumentException("Actual lighting input/result is nonfinite");}
    private static void finite(float x,float y,float z){finite(x);finite(y);finite(z);}
    private static void finite(float... values){for(float value:values)if(!Float.isFinite(value))throw new IllegalArgumentException("Actual lighting input/result is nonfinite");}
}
