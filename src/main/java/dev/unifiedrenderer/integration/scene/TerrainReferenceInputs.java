package dev.unifiedrenderer.integration.scene;

import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import java.nio.ByteBuffer;
import java.util.*;

/** Joins actual detached producers to completed reference terrain attribute words. Owns no world/GPU resource. */
public final class TerrainReferenceInputs {
    public static final int PACKED_VERTEX_BYTES=32;
    /** Bits of the first position word: three axes of ten bits, then two flags. */
    public static final int POSITION_BITS=0x3fffffff,FLUID=1<<30,POSITIVE_HANDEDNESS=1<<31;
    public record Policy(boolean separateAo,boolean oldLighting,float ambientOcclusionLevel){
        public Policy {if(!Float.isFinite(ambientOcclusionLevel)||ambientOcclusionLevel<0||ambientOcclusionLevel>1)throw new IllegalArgumentException("Actual AO strength must be0..1");}
    }
    /**
     * Everything the reference's 40-byte vertex says, in eight words. The spare bits of the position hold the flags, and the
     * material ID shares a word with the light. The section index is not needed: every section has a row of its own.
     */
    public record Packed(int positionAndFlags,int positionLow,int colorAbgr,int texture,int lightAndMaterial,
                         int normalTangent,int midpointUv,int midBlock){
    }
    public record Vertex(TerrainMeshInputs.Vertex nativeVertex,LegacyTerrainPosition.Prepared position,
                         int baseArgb,float brightness,int lightCoords,Packed packed){
        public Vertex {Objects.requireNonNull(nativeVertex);Objects.requireNonNull(position);Objects.requireNonNull(packed);if(!Float.isFinite(brightness))throw new IllegalArgumentException("Actual lighting result is nonfinite");}
    }
    public record Quad(List<Vertex> vertices,LegacyTerrainLighting.Provider tintProvider,boolean smooth,
                       LegacyTerrainAttributes.Quad attributes){
        public Quad {vertices=List.copyOf(vertices);if(vertices.size()!=4)throw new IllegalArgumentException("Four completed terrain vertices required");Objects.requireNonNull(tintProvider);Objects.requireNonNull(attributes);}
    }
    private TerrainReferenceInputs(){}
    public static Quad prepare(TerrainMeshInputs.Context context,List<TerrainMeshInputs.Vertex> actual,
                               TerrainLightingSnapshot lighting,int materialId,int sourceOrdinal,LegacyTerrainPosition.Draw draw,
                               Policy policy,TerrainLightInterpolation.Evaluator evaluator){
        return prepare(context,actual,lighting,materialId,sourceOrdinal,draw,policy,evaluator,0);
    }
    static Quad prepare(TerrainMeshInputs.Context context,List<TerrainMeshInputs.Vertex> actual,
                        TerrainLightingSnapshot lighting,int materialId,int sourceOrdinal,LegacyTerrainPosition.Draw draw,
                        Policy policy,TerrainLightInterpolation.Evaluator evaluator,int fluidLightFirst){
        Objects.requireNonNull(draw);
        if(actual.size()!=4||sourceOrdinal<0)throw new IllegalArgumentException("Actual ordered quad/source identity is missing");
        var work=new Work();
        for(int i=0;i<4;i++){var v=actual.get(i);work.corner(i,v.x(),v.y(),v.z(),v.u(),v.v());}
        work.pack(context,lighting,materialId,policy,evaluator,fluidLightFirst);
        var result=new ArrayList<Vertex>(4);
        for(int i=0;i<4;i++){
            var v=actual.get(i);
            result.add(new Vertex(v,LegacyTerrainPosition.prepare(new LegacyTerrainPosition.Vec3(v.x(),v.y(),v.z()),draw),
                    work.base[i],work.brightness[i],work.coords[i],work.packed(i)));
        }
        return new Quad(result,work.provider,work.smooth,work.attributes.quad());
    }

    /** One quad on its way to the packed words. A section uses the same object for all of its quads. */
    static final class Work {
        private static final int WORDS=PACKED_VERTEX_BYTES/Integer.BYTES;
        private final float[] x=new float[4],y=new float[4],z=new float[4],u=new float[4],v=new float[4],brightness=new float[4];
        private final int[] base=new int[4],coords=new int[4],words=new int[4*WORDS];
        private LegacyTerrainLighting.Provider provider;private final LegacyTerrainAttributes.Basis attributes=new LegacyTerrainAttributes.Basis();private boolean smooth;
        private final TerrainAttributeCodec.Scratch scratch=new TerrainAttributeCodec.Scratch();

        /** Null for the game's own sections. */
        private FarPlacement placement;
        Work(){}
        Work(FarPlacement placement){this.placement=placement;}

        void corner(int index,float x,float y,float z,float u,float v){
            this.x[index]=placement==null?x:placement.x(x);this.y[index]=y;this.z[index]=placement==null?z:placement.z(z);this.u[index]=u;this.v[index]=v;
        }

        /** Sorts the quad into its group and cluster. @param rest whether it belongs to the group that is always drawn */
        void group(QuadGroups groups,TerrainClusters clusters,boolean rest,boolean solid){
            int group=rest||!attributes.derive(x,y,z,u,v).isEmpty()?QuadGroups.REST
                    :QuadGroups.group(x,y,z,attributes.normalX,attributes.normalY,attributes.normalZ,solid);
            groups.count(group,x,y,z);clusters.add(group,x,y,z);
        }

        /** Whether the quad looks up by more than half of its normal. */
        boolean up(){
            float ax=x[2]-x[0],ay=y[2]-y[0],az=z[2]-z[0],bx=x[3]-x[1],by=y[3]-y[1],bz=z[3]-z[1];
            float nx=ay*bz-az*by,ny=az*bx-ax*bz,nz=ax*by-ay*bx;
            return ny>0&&ny*ny>.25f*(nx*nx+ny*ny+nz*nz);
        }

        /** Both sides of a fluid face use the same part of the texture; the reference puts its left and right on opposite corners. */
        void mirrorU(){
            float min=Math.min(Math.min(Math.min(u[0],u[1]),u[2]),u[3]),max=Math.max(Math.max(Math.max(u[0],u[1]),u[2]),u[3]);
            for(int i=0;i<4;i++)u[i]=u[i]==min?max:min;
        }

        /** The other side of the quad: the first corner stays, the order turns. */
        void reverse(){for(var corners:new float[][]{x,y,z,u,v}){float second=corners[1];corners[1]=corners[3];corners[3]=second;}}

        void write(ByteBuffer target,int first){
            for(int i=0;i<4;i++){int at=((first+i)&3)*WORDS;for(int word=0;word<WORDS;word++)target.putInt(words[at+word]);}
        }

        private Packed packed(int i){
            int at=i*WORDS;return new Packed(words[at],words[at+1],words[at+2],words[at+3],words[at+4],words[at+5],words[at+6],words[at+7]);
        }

        void pack(TerrainMeshInputs.Context context,TerrainLightingSnapshot lighting,int materialId,Policy policy,
                  TerrainLightInterpolation.Evaluator evaluator,int fluidLightFirst){
            Objects.requireNonNull(context);Objects.requireNonNull(lighting);Objects.requireNonNull(policy);Objects.requireNonNull(evaluator);
            evaluator.requireSource(lighting.neighborhood(),policy.ambientOcclusionLevel());
            boolean fluid=context.sourceKind()==TerrainMeshInputs.SourceKind.FLUID;
            if(fluid!=lighting.fluidFace().isPresent()||fluid==lighting.sourcePartAmbientOcclusion().isPresent())throw new IllegalArgumentException("Actual block/fluid emission and lighting provenance differ");
            if(!attributes.derive(x,y,z,u,v).isEmpty())throw new IllegalArgumentException("Actual terrain geometry has no defined reference normal/tangent");
            float extraBrightness=1;
            if(fluid){
                var emitted=lighting.fluidFace().orElseThrow();var face=Direction.valueOf(emitted.lightFace());
                for(int i=0;i<4;i++){var p=emitted.front().get(i);evaluator.corner(i,p.x(),p.y(),p.z());}
                smooth=lighting.globalAmbientOcclusion()&&emitted.waterTag();
                evaluator.fluid(face,smooth);
                provider=LegacyTerrainLighting.fluidProvider(context.fluidState().orElseThrow().registryId());
                if(policy.oldLighting()&&face.getAxis()!=Direction.Axis.Y)extraBrightness=face.getAxis()==Direction.Axis.Z?.8f:.6f;
            }else{
                for(int i=0;i<4;i++){var p=lighting.biomeVertices().get(i);evaluator.corner(i,p.modelX(),p.modelY(),p.modelZ());}
                boolean enhanced=lighting.enhancedShade();
                smooth=lighting.globalAmbientOcclusion()&&lighting.sourcePartAmbientOcclusion().orElseThrow()&&context.blockLightEmission()==0;
                evaluator.block(Direction.valueOf(context.face().orElseThrow()),direction(lighting.cullFace()),
                        policy.oldLighting()?direction(context.shadeDirectionOverride()):Direction.UP,enhanced,enhanced?evaluator.normal():0,smooth);
                provider=LegacyTerrainLighting.blockProvider(context.blockState().registryId(),lighting.nativeTintProviderOverridden().orElseThrow());
            }
            float midU=attributes.midU,midV=attributes.midV;
            int packedNormal=TerrainAttributeCodec.normalTangent(attributes.normalX,attributes.normalY,attributes.normalZ,
                    attributes.tangentX,attributes.tangentY,attributes.tangentZ,scratch),packedMid=TerrainAttributeCodec.midpointUv(midU,midV);
            int flags=(fluid?FLUID:0)|(attributes.handedness>0?POSITIVE_HANDEDNESS:0);
            boolean tinted=fluid||context.tintIndex().orElseThrow()!=-1;
            for(int i=0,at=0;i<4;i++,at+=WORDS){
                int lit=fluid?fluidLightIndex(lighting.fluidFace().orElseThrow(),i,fluidLightFirst):i;
                float bright=evaluator.brightness[lit]*extraBrightness;int color=tinted?tint(provider,lighting,i):-1,light=evaluator.light[lit];
                if(!Float.isFinite(bright))throw new IllegalArgumentException("Actual lighting result is nonfinite");
                if(lighting.modelColors().isPresent())color=net.minecraft.util.ARGB.multiply(color,lighting.modelColors().get().get(i));
                if(!fluid){int emission=context.materialLightEmission().orElseThrow();light=emission==15?0x00f000f0:LightCoordsUtil.lightCoordsWithEmission(light,emission);}
                base[i]=color;brightness[i]=bright;coords[i]=light;
                int argb=LegacyTerrainLighting.packColor(color,bright,policy.separateAo());
                int qx=LegacyTerrainPosition.quantize(x[i]),qy=LegacyTerrainPosition.quantize(y[i]),qz=LegacyTerrainPosition.quantize(z[i]);
                words[at]=LegacyTerrainPosition.high(qx,qy,qz)|flags;
                words[at+1]=LegacyTerrainPosition.low(qx,qy,qz);
                words[at+2]=(argb&0xff00ff00)|(argb>>>16&255)|(argb&255)<<16;
                words[at+3]=TerrainAttributeCodec.texture(midU,u[i])|TerrainAttributeCodec.texture(midV,v[i])<<16;
                words[at+4]=TerrainAttributeCodec.lightAndMaterial(light,materialId);
                words[at+5]=packedNormal;
                words[at+6]=packedMid;
                words[at+7]=TerrainAttributeCodec.midBlock(placement==null?x[i]:placement.beforeX(x[i]),y[i],placement==null?z[i]:placement.beforeZ(z[i]),context.blockX()&15,context.blockY()&15,context.blockZ()&15,context.blockLightEmission());
            }
        }

        private static Direction direction(Optional<String> name){return name.isPresent()?Direction.valueOf(name.get()):null;}
    }
    static int fluidLightIndex(TerrainLightingSnapshot.FluidFace face,int emittedIndex,int firstCorner){
        return (face.frontIndex(emittedIndex)-firstCorner)&3;
    }
    private static int tint(LegacyTerrainLighting.Provider provider,TerrainLightingSnapshot lighting,int vertex){
        if(provider==LegacyTerrainLighting.Provider.NATIVE_TINT_SOURCE)return lighting.nativeTint().orElseThrow();
        var policy=lighting.biomePolicy();
        if(policy.provider().orElse(null)!=provider)throw new IllegalArgumentException("Captured biome color "+policy.provider()+" is not the "+provider+" this face uses");
        if(!policy.blendEnabled())return LegacyTerrainLighting.prepareBiomeColor(provider,policy.center().orElseThrow());
        var actual=lighting.biomeVertices().get(vertex);
        var samples=actual.samples();
        int a=LegacyTerrainLighting.prepareBiomeColor(provider,samples.get(0)),b=LegacyTerrainLighting.prepareBiomeColor(provider,samples.get(1)),c=LegacyTerrainLighting.prepareBiomeColor(provider,samples.get(2)),d=LegacyTerrainLighting.prepareBiomeColor(provider,samples.get(3));
        return LegacyTerrainLighting.mix2d(a,b,c,d,actual.coordinates().fractionX(),actual.coordinates().fractionZ());
    }
}
