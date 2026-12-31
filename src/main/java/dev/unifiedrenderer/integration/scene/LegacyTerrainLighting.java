package dev.unifiedrenderer.integration.scene;

import java.util.Objects;
import java.util.Set;

/**
 * Original numerical kernels for the observed terrain lighting ABI. Native adapters must supply
 * actual pre-lighting colors, neighborhood shade samples and reference geometry interpolation.
 * Final native RGB cannot be inverted into these inputs. This class does not claim a complete AO
 * sampler, biome cache, native-provider adapter or rendered-fidelity result.
 */
public final class LegacyTerrainLighting {
    public enum Provider { GRASS,FOLIAGE,WATER,NATIVE_TINT_SOURCE }
    /** The first of the four sample points; the others are one block further in z, in x, and in both, at the same y. */
    public record SamplingCoordinates(int x,int y,int z,float fractionX,float fractionZ) {
        public SamplingCoordinates {fraction(fractionX);fraction(fractionZ);}
    }
    // Exact registrations observed in installed Sodium 0.9.2 for MC26.3. Native tint-provider
    // overrides take precedence; these identities are not a generic block-material heuristic.
    public static final Set<String> GRASS_BLOCKS=Set.of("minecraft:grass_block","minecraft:fern","minecraft:short_grass","minecraft:potted_fern","minecraft:pink_petals","minecraft:sugar_cane","minecraft:large_fern","minecraft:tall_grass");
    public static final Set<String> FOLIAGE_BLOCKS=Set.of("minecraft:oak_leaves","minecraft:jungle_leaves","minecraft:acacia_leaves","minecraft:dark_oak_leaves","minecraft:vine","minecraft:mangrove_leaves");
    public static final Set<String> WATER_BLOCKS=Set.of("minecraft:water","minecraft:bubble_column");
    public static final Set<String> WATER_FLUIDS=Set.of("minecraft:water","minecraft:flowing_water");
    private LegacyTerrainLighting(){}
    public static Provider blockProvider(String actualBlockId,boolean nativeTintProviderOverridden){
        Objects.requireNonNull(actualBlockId);
        if(!nativeTintProviderOverridden){
            if(GRASS_BLOCKS.contains(actualBlockId))return Provider.GRASS;
            if(FOLIAGE_BLOCKS.contains(actualBlockId))return Provider.FOLIAGE;
            if(WATER_BLOCKS.contains(actualBlockId))return Provider.WATER;
        }
        return Provider.NATIVE_TINT_SOURCE;
    }
    public static Provider fluidProvider(String actualFluidId){Objects.requireNonNull(actualFluidId);return WATER_FLUIDS.contains(actualFluidId)?Provider.WATER:Provider.NATIVE_TINT_SOURCE;}
    /** Model coordinates are the actual quad coordinates before section/model-position offsets. */
    public static SamplingCoordinates sampleCoordinates(int blockX,int blockY,int blockZ,float modelX,float modelY,float modelZ){
        float x=finite(modelX)-0.5f,y=finite(modelY)-0.5f,z=finite(modelZ)-0.5f;
        int ix=floor(x),iy=floor(y),iz=floor(z);
        int sx=Math.addExact(blockX,ix),sy=Math.addExact(blockY,iy),sz=Math.addExact(blockZ,iz);
        // The points one block further must exist as well.
        Math.addExact(sx,1);Math.addExact(sz,1);
        return new SamplingCoordinates(sx,sy,sz,x-ix,z-iz);
    }
    /** Grass/foliage force opaque; water preserves an existing alpha and fixes zero-alpha RGB. */
    public static int prepareBiomeColor(Provider provider,int actualBiomeColor){
        return switch(Objects.requireNonNull(provider)){
            case GRASS,FOLIAGE->actualBiomeColor|0xff000000;
            case WATER->(actualBiomeColor&0xff000000)==0?actualBiomeColor|0xff000000:actualBiomeColor;
            case NATIVE_TINT_SOURCE->actualBiomeColor;
        };
    }
    /** Apply the configured AO strength before the reference sample cache's 1/4096 quantization. */
    public static float sampleAo(float actualNativeShade,float actualAmbientOcclusionLevel){
        unit(actualNativeShade);unit(actualAmbientOcclusionLevel);
        float adjusted=1-actualAmbientOcclusionLevel*(1-actualNativeShade);
        return ((int)(adjusted*4096f)&0xffff)*(1f/4096f);
    }
    /** A completed reference brightness is required: raw vanilla quad AO is not interchangeable. */
    public static int packColor(int actualBaseArgb,float actualReferenceBrightness,boolean separateAo){
        int brightness=normalizedByte(actualReferenceBrightness);
        if(separateAo)return actualBaseArgb&0x00ffffff|brightness<<24;
        int result=actualBaseArgb&0xff000000;
        for(int shift=0;shift<24;shift+=8)result|=((((actualBaseArgb>>>shift)&255)*brightness+255)>>>8)<<shift;
        return result;
    }
    public static int multiplyArgb(int actualBaseArgb,int actualTintArgb){
        int result=0;
        for(int shift=0;shift<32;shift+=8)result|=((((actualBaseArgb>>>shift)&255)*((actualTintArgb>>>shift)&255)+255)>>>8)<<shift;
        return result;
    }
    /** Two sequential byte-rounded interpolations, rather than a single float bilinear sum. */
    public static int mix2d(int x0z0,int x0z1,int x1z0,int x1z1,float fractionX,float fractionZ){
        int x=normalizedByte(fractionX),z=normalizedByte(fractionZ),result=0;
        for(int shift=0;shift<32;shift+=8){
            int first=blend((x0z0>>>shift)&255,(x1z0>>>shift)&255,x);
            int second=blend((x0z1>>>shift)&255,(x1z1>>>shift)&255,x);
            result|=blend(first,second,z)<<shift;
        }
        return result;
    }
    public static int normalizedByte(float actualNormalized){unit(actualNormalized);return (int)(actualNormalized*255f)&255;}
    private static int blend(int a,int b,int factor){return (a*(255-factor)+b*factor+255)>>>8;}
    private static int floor(float value){double result=Math.floor(value);if(result<Integer.MIN_VALUE||result>Integer.MAX_VALUE)throw new IllegalArgumentException("Biome sample coordinate outside int range");return (int)result;}
    private static void fraction(float value){unit(value);if(value==1)throw new IllegalArgumentException("Actual fractional coordinate must be below one");}
    private static void unit(float value){if(!Float.isFinite(value)||value<0||value>1)throw new IllegalArgumentException("Missing/nonfinite/out-of-range actual normalized lighting input");}
    private static float finite(float value){if(!Float.isFinite(value))throw new IllegalArgumentException("Nonfinite actual terrain model coordinate");return value;}
}
