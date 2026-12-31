package dev.unifiedrenderer.integration.scene;

import org.joml.Vector3f;
import java.util.Objects;

/** Original host implementation of the inspected packed terrain attribute meanings. */
public final class TerrainAttributeCodec {
    public record DecodedBasis(LegacyTerrainAttributes.Vec3 normal,LegacyTerrainAttributes.Vec4 tangent){
        public DecodedBasis {Objects.requireNonNull(normal);Objects.requireNonNull(tangent);}
    }
    private TerrainAttributeCodec(){}
    /** Octahedral12+12 normal and an eight-bit diamond tangent angle. Handedness is a separate bit. */
    public static int normalTangent(LegacyTerrainAttributes.Vec3 normal,LegacyTerrainAttributes.Vec4 tangent){
        return normalTangent(normal.x(),normal.y(),normal.z(),tangent.x(),tangent.y(),tangent.z(),new Scratch());
    }
    /** For one thread that packs many quads. */
    static final class Scratch {private final Vector3f normal=new Vector3f(),first=new Vector3f(),second=new Vector3f(),projection=new Vector3f();}
    static int normalTangent(float nx,float ny,float nz,float tx,float ty,float tz,Scratch scratch){
        Vector3f n=scratch.normal.set(nx,ny,nz).normalize();requireFinite(n);
        float sign=n.z>=0?1:-1,a=-1/(sign+n.z),b=n.x*n.y*a;
        Vector3f first=scratch.first.set(1+sign*n.x*n.x*a,sign*b,-sign*n.x).normalize();
        Vector3f second=scratch.second.set(n.y*first.z-n.z*first.y,n.z*first.x-n.x*first.z,n.x*first.y-n.y*first.x);
        float dot=(n.x*tx+n.y*ty)+n.z*tz;
        Vector3f projection=scratch.projection.set(tx,ty,tz).sub(n.x*dot,n.y*dot,n.z*dot);
        if(projection.lengthSquared()>1e-20f)projection.normalize();else projection.set(first);
        float u=projection.dot(first),v=projection.dot(second),denominator=Math.abs(u)+Math.abs(v);
        float diamond;
        if(denominator<=1e-20f)diamond=.5f;
        else {float hemisphere=v>=0?1:-1;diamond=-hemisphere*.25f*(u/denominator)+.5f+hemisphere*.25f;}
        int angle=Math.min(256,Math.max(0,Math.round(diamond*256)))&255;
        return octNormal(nx,ny,nz)|angle<<24;
    }
    public static int octNormal(float x,float y,float z){
        finite(x,y,z);float inverse=1/((Math.abs(x)+Math.abs(y))+Math.abs(z));
        if(!Float.isFinite(inverse))throw new IllegalArgumentException("Actual normal is undefined");
        float a=x*inverse,b=y*inverse;
        float ex=z>0?a:(1-Math.abs(b))*(a>=0?1:-1),ey=z>0?b:(1-Math.abs(a))*(b>=0?1:-1);
        return (snorm12(ex)&4095)<<12|(snorm12(ey)&4095);
    }
    private static int snorm12(float v){int result=Math.round(Math.max(-1,Math.min(1,v))*2047);return result==-2048?-2047:result;}
    /** Detached CPU reconstruction for oracle/diagnostics; production shaders may decode the same packed words. */
    public static DecodedBasis decodeBasis(int packed,boolean positiveHandedness){
        float x=((packed<<8)>>20)*(1f/2047),y=((packed<<20)>>20)*(1f/2047),z=(1-Math.abs(x))-Math.abs(y);
        if(z<0){float old=x;x=(1-Math.abs(y))*(old>=0?1:-1);y=(1-Math.abs(old))*(y>=0?1:-1);}
        Vector3f n=new Vector3f(x,y,z).normalize();requireFinite(n);
        float sign=n.z>=0?1:-1,a=-1/(sign+n.z),b=n.x*n.y*a;
        // The decoder's algebraic ONB is deliberately not the encoder's normalized/cross ONB.
        Vector3f first=new Vector3f(1+sign*n.x*n.x*a,sign*b,-sign*n.x),second=new Vector3f(b,sign+n.y*n.y*a,-n.y);
        float p=(packed>>>24)/256f,du=1-4*Math.abs(p-.5f),dv=(p>=.5f?1:-1)*(1-Math.abs(du));
        Vector3f t=new Vector3f(du*first.x+dv*second.x,du*first.y+dv*second.y,du*first.z+dv*second.z).normalize();requireFinite(t);
        return new DecodedBasis(new LegacyTerrainAttributes.Vec3(n.x,n.y,n.z),new LegacyTerrainAttributes.Vec4(t.x,t.y,t.z,positiveHandedness?1:-1));
    }
    /** Midpoint uses the old unsigned16-bit scale, unlike the diffuse15-bit coordinates. */
    public static int midpointUv(float u,float v){finite(u,v);return Math.round(u*32768)&65535|(Math.round(v*32768)&65535)<<16;}
    public static float midpointU(int packed){return (packed&65535)*(1f/32768);}
    public static float midpointV(int packed){return (packed>>>16)*(1f/32768);}
    public static int texture(float midpoint,float actualVertexUv){
        finite(midpoint,actualVertexUv);int direction=actualVertexUv<midpoint?1:-1;
        return (Math.round(actualVertexUv*32768)+direction)&32767|(direction>>>31)<<15;
    }
    public static float textureCoordinate(int encoded){return (encoded&32767)*(1f/32768);}
    public static float textureBias(int encoded){return (encoded&32768)==0?-1:1;}
    public static int light(int actualLightCoords){return Math.min(240,actualLightCoords&255)|Math.min(240,actualLightCoords>>>16&255)<<8;}
    /** Light below, the ID plus one above. Shader packs number blocks with 16 bits; -1 is a block the pack does not name. */
    public static int lightAndMaterial(int actualLightCoords,int materialId){
        if(materialId < -1||materialId>65534)throw new IllegalArgumentException("The pack gives a block the ID "+materialId+", which does not fit 16 bits");
        return light(actualLightCoords)|(materialId+1)<<16;
    }
    /** Original local block center delta before position compression, with separately captured emission. */
    public static int midBlock(float nativeLocalX,float nativeLocalY,float nativeLocalZ,int localBlockX,int localBlockY,int localBlockZ,int actualBlockEmission){
        finite(nativeLocalX,nativeLocalY,nativeLocalZ);if(actualBlockEmission<0||actualBlockEmission>15)throw new IllegalArgumentException("Actual block emission must be0..15");
        float x=((localBlockX&65535)+.5f)-nativeLocalX,y=((localBlockY&65535)+.5f)-nativeLocalY,z=((localBlockZ&65535)+.5f)-nativeLocalZ;
        return ((int)(x*64)&255)|((int)(y*64)&255)<<8|((int)(z*64)&255)<<16|actualBlockEmission<<24;
    }
    /** Source shader sees signed-normalized bytes multiplied by127, including saturation of byte-128. */
    public static LegacyTerrainAttributes.Vec4 decodeMidBlock(int packed){
        return new LegacyTerrainAttributes.Vec4(snorm8(packed),snorm8(packed>>>8),snorm8(packed>>>16),snorm8(packed>>>24));
    }
    private static float snorm8(int value){return Math.max(-1,(byte)value/127f)*127f;}
    private static void requireFinite(Vector3f v){finite(v.x,v.y,v.z);}
    private static void finite(float x,float y){if(!Float.isFinite(x)||!Float.isFinite(y))throw new IllegalArgumentException("Actual terrain attribute is nonfinite");}
    private static void finite(float x,float y,float z){finite(x,y);finite(z,0);}
}
