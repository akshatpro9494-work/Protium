package dev.unifiedrenderer.integration.scene;

import java.util.Objects;

/**
 * Original host model of the observed MC26.3 Sodium/Iris terrain position ABI. The legacy vertex
 * is camera-relative before model-view multiplication; translating the matrix instead would
 * change shaders that read gl_Vertex directly. This owns no mesh, camera, matrix or GPU state.
 */
public final class LegacyTerrainPosition {
    public static final int POSITION_BITS=20,POSITION_COORDINATES=1<<POSITION_BITS,POSITION_MASK=POSITION_COORDINATES-1;
    public static final int REGION_SECTIONS_X=8,REGION_SECTIONS_Y=4,REGION_SECTIONS_Z=8;
    public static final float POSITION_SCALE=32f/POSITION_COORDINATES,POSITION_OFFSET=-8f;
    public record Vec3(float x,float y,float z){public Vec3{finite(x);finite(y);finite(z);}}
    public record Vec4(float x,float y,float z,float w){public Vec4{finite(x);finite(y);finite(z);finite(w);}}
    public record Axis(int integral,float fraction){public Axis{finite(fraction);if(fraction < -1||fraction > 1)throw new IllegalArgumentException("Invalid split camera fraction");}}
    public record Camera(Axis x,Axis y,Axis z){public Camera{Objects.requireNonNull(x);Objects.requireNonNull(y);Objects.requireNonNull(z);}}
    public record Origin(int x,int y,int z){}
    public record Encoded(int high,int low){}
    /** Draw translation is the region-local section offset. Model-view remains a separate input. */
    public record Draw(Origin sectionOrigin,Origin regionOrigin,int localSectionIndex,Camera camera,Vec3 regionOffset,Vec3 drawTranslation){
        public Draw {
            Objects.requireNonNull(sectionOrigin);Objects.requireNonNull(regionOrigin);Objects.requireNonNull(camera);Objects.requireNonNull(regionOffset);Objects.requireNonNull(drawTranslation);
            if(localSectionIndex<0||localSectionIndex>=256)throw new IllegalArgumentException("Invalid actual local section index");
        }
    }
    public record Prepared(Vec3 actualNativeLocal,Encoded encoded,Vec3 decodedLocal,Draw draw,Vec4 shaderVertex){
        public Prepared{Objects.requireNonNull(actualNativeLocal);Objects.requireNonNull(encoded);Objects.requireNonNull(decodedLocal);Objects.requireNonNull(draw);Objects.requireNonNull(shaderVertex);}
    }
    private LegacyTerrainPosition(){}
    public static Axis cameraAxis(double actualCamera){
        if(!Double.isFinite(actualCamera)||actualCamera<Integer.MIN_VALUE||actualCamera>Integer.MAX_VALUE)throw new IllegalArgumentException("Actual camera is outside the bounded native int domain");
        int integral=(int)actualCamera;
        float rawFraction=(float)(actualCamera-integral);
        // Not rounded to 1/65536 any more.
        float fraction=rawFraction;
        return new Axis(integral,fraction);
    }
    public static Camera camera(double x,double y,double z){return new Camera(cameraAxis(x),cameraAxis(y),cameraAxis(z));}
    public static Draw draw(int actualSectionOriginX,int actualSectionOriginY,int actualSectionOriginZ,double cameraX,double cameraY,double cameraZ){
        if((actualSectionOriginX&15)!=0||(actualSectionOriginY&15)!=0||(actualSectionOriginZ&15)!=0)throw new IllegalArgumentException("Actual section render origins must be 16-block aligned");
        var section=new Origin(actualSectionOriginX,actualSectionOriginY,actualSectionOriginZ);
        var region=new Origin(actualSectionOriginX&-128,actualSectionOriginY&-64,actualSectionOriginZ&-128);
        int index=localSectionIndex(actualSectionOriginX>>4,actualSectionOriginY>>4,actualSectionOriginZ>>4);
        var camera=camera(cameraX,cameraY,cameraZ);
        var offset=new Vec3(regionOffset(section.x,camera.x),regionOffset(section.y,camera.y),regionOffset(section.z,camera.z));
        return new Draw(section,region,index,camera,offset,new Vec3(-camera.x.fraction,-camera.y.fraction,-camera.z.fraction));
    }
    public static int localSectionIndex(int sectionX,int sectionY,int sectionZ){return ((sectionX&7)<<5)|(sectionY&3)|((sectionZ&7)<<2);}
    public static Vec3 drawTranslation(int index){
        if(index<0||index>=256)throw new IllegalArgumentException("Local section index outside actual 8x4x8 region");
        return new Vec3(((index>>>5)&7)*16f,(index&3)*16f,((index>>>2)&7)*16f);
    }
    /** Fails closed outside the representable terrain band instead of accepting encoder wraparound. */
    public static int quantize(float actualNativeLocal){
        finite(actualNativeLocal);if(actualNativeLocal < -8||actualNativeLocal>=24)throw new IllegalArgumentException("Actual local terrain position is outside the reference encoder band [-8,24)");
        return (int)(((8f+actualNativeLocal)/32f)*POSITION_COORDINATES)&POSITION_MASK;
    }
    public static Encoded encode(Vec3 actualNativeLocal){
        Objects.requireNonNull(actualNativeLocal);int x=quantize(actualNativeLocal.x),y=quantize(actualNativeLocal.y),z=quantize(actualNativeLocal.z);
        int high=high(x,y,z),low=low(x,y,z);
        return new Encoded(high,low);
    }
    /** The packed words of three quantized axes. */
    static int high(int x,int y,int z){return ((x>>>10)&1023)|(((y>>>10)&1023)<<10)|(((z>>>10)&1023)<<20);}
    static int low(int x,int y,int z){return (x&1023)|((y&1023)<<10)|((z&1023)<<20);}
    public static Vec3 decode(Encoded encoded){
        Objects.requireNonNull(encoded);
        return new Vec3(decodeAxis(encoded.high,encoded.low,0),decodeAxis(encoded.high,encoded.low,10),decodeAxis(encoded.high,encoded.low,20));
    }
    public static Prepared prepare(Vec3 actualNativeLocal,Draw draw){
        Objects.requireNonNull(draw);var encoded=encode(actualNativeLocal);var local=decode(encoded);
        // Preserve the transformed source's left-to-right fp32 additions. Combining the
        // translations first or subtracting the double camera directly gives different bits.
        var shader=new Vec4((local.x+draw.regionOffset.x)+draw.drawTranslation.x,
                (local.y+draw.regionOffset.y)+draw.drawTranslation.y,
                (local.z+draw.regionOffset.z)+draw.drawTranslation.z,1);
        return new Prepared(actualNativeLocal,encoded,local,draw,shader);
    }
    /** One axis of a packed position; {@code shift} is 0, 10 or 20. */
    static float decodeAxis(int high,int low,int shift){
        if(((high|low)&0xc0000000)!=0)throw new IllegalArgumentException("Position words carry bits outside the actual 3x10-bit packing");
        int quantized=(((high>>>shift)&1023)<<10)|((low>>>shift)&1023);return quantized*POSITION_SCALE+POSITION_OFFSET;
    }
    static float regionOffset(int regionOrigin,Axis camera){return (float)Math.subtractExact(regionOrigin,camera.integral);}
    private static void finite(float value){if(!Float.isFinite(value))throw new IllegalArgumentException("Nonfinite actual terrain position input");}
}
