package dev.unifiedrenderer.integration.scene;

import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import java.util.*;

/** Detached producer inputs. They permit reference lighting evaluation without retaining a world. */
public record TerrainLightingSnapshot(GameTerrainLightSamples.Field neighborhood,boolean globalAmbientOcclusion,
                                      Optional<Boolean> sourcePartAmbientOcclusion,Optional<String> cullFace,
                                      Optional<Boolean> nativeTintProviderOverridden,OptionalInt nativeTint,
                                      List<BiomeVertex> biomeVertices,BiomePolicy biomePolicy,Optional<FluidFace> fluidFace,
                                      Optional<List<Integer>> modelColors,boolean enhancedShade) {
    /** A face of the game's own: no colors, and lit as the game does it. Only a mod's model asks for Fabric's enhanced shading. */
    public TerrainLightingSnapshot(GameTerrainLightSamples.Field neighborhood,boolean globalAmbientOcclusion,
                                   Optional<Boolean> sourcePartAmbientOcclusion,Optional<String> cullFace,
                                   Optional<Boolean> nativeTintProviderOverridden,OptionalInt nativeTint,
                                   List<BiomeVertex> biomeVertices,BiomePolicy biomePolicy,Optional<FluidFace> fluidFace){
        this(neighborhood,globalAmbientOcclusion,sourcePartAmbientOcclusion,cullFace,nativeTintProviderOverridden,nativeTint,
                biomeVertices,biomePolicy,fluidFace,Optional.empty(),false);
    }
    /** Conservative copied-object charges, not measured JVM heap allocation sizes: of one face, and of the light its whole block shares. */
    public static final int FACE_CHARGED_BYTES=1536,NEIGHBORHOOD_CHARGED_BYTES=8192-FACE_CHARGED_BYTES;
    /**
     * The one biome color a face uses, or none. Averaging a biome color is the most expensive part of the capture, so
     * nothing else is sampled: the four points around each vertex when blending is on, else the block's own color.
     */
    public record BiomePolicy(int blendRadius,Optional<LegacyTerrainLighting.Provider> provider,OptionalInt center){
        public static final BiomePolicy NONE=new BiomePolicy(0,Optional.empty(),OptionalInt.empty());
        public BiomePolicy {
            if(blendRadius<0)throw new IllegalArgumentException("Actual biome blend radius cannot be negative");
            if(provider.filter(p->p==LegacyTerrainLighting.Provider.NATIVE_TINT_SOURCE).isPresent())throw new IllegalArgumentException("A native tint is not a biome color");
            if(center.isPresent()!=(provider.isPresent()&&blendRadius==0))throw new IllegalArgumentException("The block's own biome color is needed exactly when a biome face is not blended");
        }
        public boolean blendEnabled(){return blendRadius>0;}
        boolean samplesVertices(){return provider.isPresent()&&blendEnabled();}
    }
    public record ModelPoint(float x,float y,float z){
        public ModelPoint {if(!Float.isFinite(x)||!Float.isFinite(y)||!Float.isFinite(z))throw new IllegalArgumentException("Missing actual fluid model position");}
    }
    /** The native addFace front quad is retained when the native renderer emits its reversed back. */
    public record FluidFace(String lightFace,List<ModelPoint> front,boolean reversed,boolean waterTag,boolean includedInShadow,
                            boolean needsShadowBack){
        public FluidFace(String lightFace,List<ModelPoint> front,boolean reversed,boolean waterTag){
            this(lightFace,front,reversed,waterTag,true,false);
        }
        public FluidFace {
            net.minecraft.core.Direction.valueOf(Objects.requireNonNull(lightFace));front=List.copyOf(front);
            if(front.size()!=4)throw new IllegalArgumentException("Actual fluid face requires four ordered front vertices");
        }
        public int frontIndex(int emittedIndex){Objects.checkIndex(emittedIndex,4);return reversed?(4-emittedIndex)&3:emittedIndex;}
    }
    TerrainLightingSnapshot shadowBack() {
        var front = fluidFace.orElseThrow();
        if (!front.needsShadowBack()) throw new IllegalStateException("No additional shadow underside");
        return new TerrainLightingSnapshot(neighborhood, globalAmbientOcclusion, sourcePartAmbientOcclusion, cullFace,
                nativeTintProviderOverridden, nativeTint, ShadowTerrainMesh.reversedFluidWinding(biomeVertices), biomePolicy,
                Optional.of(new FluidFace(front.lightFace(), front.front(), true, front.waterTag(), true, false)));
    }
    /** Without samples the coordinates of the sample points are not needed and may be missing. */
    public record BiomeVertex(float modelX,float modelY,float modelZ,
                              LegacyTerrainLighting.SamplingCoordinates coordinates,
                              List<Integer> samples) {
        public BiomeVertex {
            if(!Float.isFinite(modelX)||!Float.isFinite(modelY)||!Float.isFinite(modelZ))throw new IllegalArgumentException("Missing actual model coordinate");
            samples=List.copyOf(samples);if(!samples.isEmpty())Objects.requireNonNull(coordinates);
            if(!samples.isEmpty()&&samples.size()!=4)throw new IllegalArgumentException("A biome path needs its four actual native samples");
        }
    }
    public TerrainLightingSnapshot {
        Objects.requireNonNull(neighborhood);Objects.requireNonNull(sourcePartAmbientOcclusion);Objects.requireNonNull(cullFace);
        Objects.requireNonNull(nativeTintProviderOverridden);Objects.requireNonNull(nativeTint);
        Objects.requireNonNull(fluidFace);
        Objects.requireNonNull(biomePolicy);
        if(modelColors.isPresent()&&modelColors.get().size()!=4)throw new IllegalArgumentException("A face has four corner colors");
        cullFace.ifPresent(net.minecraft.core.Direction::valueOf);
        if(sourcePartAmbientOcclusion.isPresent()!=nativeTintProviderOverridden.isPresent())throw new IllegalArgumentException("Block AO and tint registration provenance must be captured together");
        if(sourcePartAmbientOcclusion.isEmpty()&&cullFace.isPresent())throw new IllegalArgumentException("Fluid cannot invent a model cull face");
        if(sourcePartAmbientOcclusion.isPresent()&&fluidFace.isPresent())throw new IllegalArgumentException("Block cannot contain fluid emission provenance");
        biomeVertices=List.copyOf(biomeVertices);if(biomeVertices.size()!=4)throw new IllegalArgumentException("Actual quad lighting capture requires four vertices");
        for(var vertex:biomeVertices)if(vertex.samples().isEmpty()==biomePolicy.samplesVertices())throw new IllegalArgumentException("Biome samples differ from the color this face uses");
        var origin=neighborhood.origin();
        for(var vertex:biomeVertices)if(vertex.coordinates()!=null&&!vertex.coordinates().equals(LegacyTerrainLighting.sampleCoordinates(origin.x(),origin.y(),origin.z(),vertex.modelX(),vertex.modelY(),vertex.modelZ())))
            throw new IllegalArgumentException("Biome samples belong to another block/model vertex");
        if(fluidFace.isPresent())for(int i=0;i<4;i++){
            var face=fluidFace.orElseThrow();var expected=face.front().get(face.frontIndex(i));var actual=biomeVertices.get(i);
            if(Float.floatToRawIntBits(expected.x())!=Float.floatToRawIntBits(actual.modelX())||Float.floatToRawIntBits(expected.y())!=Float.floatToRawIntBits(actual.modelY())||Float.floatToRawIntBits(expected.z())!=Float.floatToRawIntBits(actual.modelZ()))
                throw new IllegalArgumentException("Actual fluid back/front order differs from its emission provenance");
        }
    }
    /** {@code provider} is the one {@link TerrainReferenceInputs} resolves for the same face. */
    public static BiomePolicy captureBiomePolicy(BlockAndTintGetter world,BlockPos position,boolean tinted,LegacyTerrainLighting.Provider provider){
        if(!tinted||provider==LegacyTerrainLighting.Provider.NATIVE_TINT_SOURCE)return BiomePolicy.NONE;
        int radius=net.minecraft.client.Minecraft.getInstance().options.biomeBlendRadius().get();
        return new BiomePolicy(radius,Optional.of(provider),radius>0?OptionalInt.empty():OptionalInt.of(color(world,position,provider)));
    }
    static int color(BlockAndTintGetter world,BlockPos position,LegacyTerrainLighting.Provider provider){
        return switch(provider){
            case GRASS->BiomeColors.getAverageGrassColor(world,position);case FOLIAGE->BiomeColors.getAverageFoliageColor(world,position);
            case WATER->BiomeColors.getAverageWaterColor(world,position);case NATIVE_TINT_SOURCE->throw new AssertionError(provider);
        };
    }
    static BiomeVertex captureBiome(GameTerrainLightSamples.Section section,BlockPos block,BiomePolicy policy,float x,float y,float z){
        if(!policy.samplesVertices())return new BiomeVertex(x,y,z,null,List.of());
        var at=LegacyTerrainLighting.sampleCoordinates(block.getX(),block.getY(),block.getZ(),x,y,z);
        var provider=policy.provider().orElseThrow();
        return new BiomeVertex(x,y,z,at,List.of(section.biome(provider,at.x(),at.y(),at.z()),section.biome(provider,at.x(),at.y(),at.z()+1),
                section.biome(provider,at.x()+1,at.y(),at.z()),section.biome(provider,at.x()+1,at.y(),at.z()+1)));
    }
}
