package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.game.Terrain;
import dev.unifiedrenderer.game.Models;
import com.google.common.collect.MapMaker;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import dev.unifiedrenderer.integration.GameInputDispatch;
import dev.unifiedrenderer.integration.MinecraftFrameInputs;
import dev.unifiedrenderer.integration.features.connected.Glow;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.block.*;
import net.minecraft.client.renderer.chunk.*;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.FluidState;
import org.joml.Vector3fc;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import java.util.stream.Stream;
import static dev.unifiedrenderer.integration.scene.TerrainMeshInputs.*;

/** Actual rebuild ingress. Captures detached inputs; never rewrites, stages or owns the game's geometry. */
public final class SceneTerrainInputs {
    private static final boolean PROBE=Boolean.getBoolean("unifiedrenderer.terrainInputsProbe");
    private static final boolean SHADOW_RASTER=dev.unifiedrenderer.integration.RenderMode.CURRENT.rendersNatively()
            ||System.getProperty("unifiedrenderer.shadowRasterTargetSha256")!=null;
    private static final boolean TARGETED=PROBE||Boolean.getBoolean("unifiedrenderer.liveShadowCompute");
    private static final boolean ENABLED=TARGETED||SHADOW_RASTER||Boolean.getBoolean("unifiedrenderer.terrainInputs");
    private static final Arena ARENA=new Arena(new Limits(8192,1_000_000,Long.getLong("unifiedrenderer.terrainInputBudgetBytes",
            dev.unifiedrenderer.integration.RenderMode.CURRENT==dev.unifiedrenderer.integration.RenderMode.PLAY?1L<<30:256L<<20)),SHADOW_RASTER);
    private static final Map<ClientLevel,Long> WORLDS=Collections.synchronizedMap(new WeakHashMap<>());
    private static final AtomicLong WORLD_IDS=new AtomicLong(),GENERATIONS=new AtomicLong();
    private static final ThreadLocal<Capture> CURRENT=new ThreadLocal<>();
    private record ProbeTarget(int x,int y,int z){}
    private static volatile ProbeTarget probeTarget;
    /** Sections whose meshes are captured; no node set means every section of the world. */
    private record ShadowSelection(ClientLevel world,Set<Long> nodes) {
        boolean contains(long node){return nodes==null||nodes.contains(node);}
    }
    private static volatile ShadowSelection shadowSelection;
    private static final ArrayBlockingQueue<MeshBinding> PUBLISHED=new ArrayBlockingQueue<>(64);
    private static final LongAdder COMPILED=new LongAdder(),VERIFIED_BYTES=new LongAdder(),PUBLICATIONS=new LongAdder(),RELEASED=new LongAdder(),STALE=new LongAdder(),COMPILE_NANOS=new LongAdder();
    private static final AtomicReference<String> FAILURE=new AtomicReference<>();
    private SceneTerrainInputs(){}
    public static boolean enabled(){return ENABLED;}
    public static void probeTarget(int sectionX,int sectionY,int sectionZ){
        if(!TARGETED)throw new IllegalStateException("Terrain probe target requires explicit fixture mode");
        probeTarget=new ProbeTarget(sectionX,sectionY,sectionZ);
    }
    public static void stopProbePublications(){if(TARGETED){probeTarget=null;PUBLISHED.clear();}}
    public static void selectShadowCasters(ClientLevel world,Set<Long> nodes){
        if(!SHADOW_RASTER)throw new IllegalStateException("Shadow caster mesh capture requires the isolated raster");
        shadowSelection=world==null?null:new ShadowSelection(world,Set.copyOf(nodes));
    }
    /** Captures every section the game compiles for {@code world}, so nothing is compiled twice when it becomes visible. */
    public static void selectWholeWorld(ClientLevel world){
        if(!SHADOW_RASTER)throw new IllegalStateException("Terrain mesh capture requires the isolated raster");
        var current=shadowSelection;
        if(current==null||current.world()!=world||current.nodes()!=null)shadowSelection=new ShadowSelection(Objects.requireNonNull(world),null);
    }
    public static String failureReason(){return FAILURE.get();}
    /** Capturing goes on after a failure; clearing it lets the next one be seen. */
    public static void clearFailure(){FAILURE.set(null);}
    public static Map<String,Object> statistics(){
        return Map.of("enabled",ENABLED,"compiledGenerations",COMPILED.sum(),"nativeCpuBytesVerified",VERIFIED_BYTES.sum(),
                "publishedGenerations",PUBLICATIONS.sum(),"staleGenerations",STALE.sum(),"releasedGenerations",RELEASED.sum(),"compileMicros",COMPILE_NANOS.sum()/1000,"arena",ARENA.usage());
    }
    /** Meshes the game has put in place since the start. */
    public static long published(){return PUBLICATIONS.sum();}
    private static long epoch(ClientLevel world){synchronized(WORLDS){return WORLDS.computeIfAbsent(Objects.requireNonNull(world),ignored->WORLD_IDS.incrementAndGet());}}
    public static SectionCompiler.Results compile(SectionCompiler compiler,SectionPos section,RenderSectionRegion region,
                                                  VertexSorting sorting,SectionBufferBuilderPack buffers){
        return compile(compiler,section,region,sorting,buffers,(result,packet)->{
            // The vanilla EMPTY fast path discards its temporary CompiledSectionMesh.
            if(result.renderedLayers.isEmpty())return false;
            var captured=SHADOW_RASTER?new CapturedMesh(null,ShadowTerrainMesh.prepare(packet)):new CapturedMesh(packet,null);
            ((TerrainResultsOwner)(Object)result).unifiedRenderer$attachTerrainInputs(captured);
            return !SHADOW_RASTER;
        });
    }
    /** Builds terrain that the game has no section for. @return the mesh of each part, none when there is nothing to draw, or null when the capture failed */
    public static List<MeshBinding> compileFar(SectionCompiler compiler,SectionPos section,RenderSectionRegion region,VertexSorting sorting,
                                               SectionBufferBuilderPack buffers,List<FarPlacement> parts){
        var meshes=new ArrayList<MeshBinding>(parts.size());
        var result=compile(compiler,section,region,sorting,buffers,(compiled,packet)->{
            if(!compiled.renderedLayers.isEmpty())for(var part:parts)meshes.add(new MeshBinding(ShadowTerrainMesh.prepare(packet,part),part));
            return false;
        });
        boolean complete=result.renderedLayers.isEmpty()||meshes.size()==parts.size();
        result.release();
        return complete?meshes:null;
    }
    private interface Taker{
        /** @return whether the packet has a new owner */
        boolean take(SectionCompiler.Results result,Packet packet);
    }
    private static SectionCompiler.Results compile(SectionCompiler compiler,SectionPos section,RenderSectionRegion region,
                                                   VertexSorting sorting,SectionBufferBuilderPack buffers,Taker taker){
        if(!ENABLED)return compiler.compile(section,region,sorting,buffers);
        if(TARGETED){var target=probeTarget;if(target==null||target.x()!=section.x()||target.y()!=section.y()||target.z()!=section.z())return compiler.compile(section,region,sorting,buffers);}
        if(SHADOW_RASTER){
            var selection=shadowSelection;
            if(selection==null||selection.world()!=((TerrainRegionWorld)(Object)region).unifiedRenderer$terrainLevel()
                    ||!selection.contains(section.asLong()))return compiler.compile(section,region,sorting,buffers);
        }
        if(CURRENT.get()!=null)throw new IllegalStateException("Terrain compile capture must not nest");
        Capture capture=null;long started=System.nanoTime();
        try{
            long worldEpoch=epoch(((TerrainRegionWorld)(Object)region).unifiedRenderer$terrainLevel());
            capture=new Capture(ARENA.begin(new Generation(worldEpoch,GENERATIONS.incrementAndGet(),section.x(),section.y(),section.z())));
            CURRENT.set(capture);
        }catch(RuntimeException|LinkageError failure){failed(failure);}
        try{
            var result=compiler.compile(section,region,sorting,buffers);
            if(capture!=null&&capture.valid){
                Packet packet=capture.builder.finish();boolean transferred=false;
                try{
                    for(var layer:Layer.values()){
                        var part=ChunkSectionLayer.valueOf(layer.name());var mesh=result.renderedLayers.get(part);
                        ByteBuffer actual=mesh==null?ByteBuffer.allocate(0):Terrain.vertices(mesh,part);
                        int count=packet.verifyBlock28(layer,actual,Terrain.ROUNDING);
                        if(mesh!=null&&mesh.drawState().vertexCount()!=packet.quads(layer).size()*4)
                            throw new IllegalStateException("Actual mesh draw state differs from captured BLOCK28 emission");
                        VERIFIED_BYTES.add(count);
                    }
                    COMPILED.increment();
                    transferred=taker.take(result,packet);
                }catch(RuntimeException|LinkageError failure){failed(failure);}
                finally{if(!transferred)packet.close();}
            }
            return result;
        }finally{
            CURRENT.remove();COMPILE_NANOS.add(System.nanoTime()-started);
            if(capture!=null)capture.builder.close();
        }
    }
    public static BlockQuadOutput blockOutput(BlockQuadOutput original,BlockAndTintGetter world,BlockPos position,BlockState state,boolean forceOpaque,ChunkSectionLayer packLayer,boolean ambientOcclusion){
        var capture=CURRENT.get();if(capture==null||!capture.valid)return original;
        capture.beginBlock();
        // Most blocks are buried and emit no face, so everything about one is read with the first face.
        var output=capture.output;output.begin(original,world,position,state,forceOpaque,packLayer,ambientOcclusion);
        capture.source=output;capture.packLayer=packLayer;capture.ambientOcclusion=ambientOcclusion;
        return output;
    }
    /** The faces of the block at hand. The game is done with one block before it begins the next, so one object serves a section. */
    private static final class BlockOutput extends BlockSource implements BlockQuadOutput {
        private BlockQuadOutput original;private boolean forceOpaque,ambientOcclusion;private ChunkSectionLayer packLayer;
        BlockOutput(Capture capture){super(capture);}
        void begin(BlockQuadOutput original,BlockAndTintGetter world,BlockPos position,BlockState state,boolean forceOpaque,ChunkSectionLayer packLayer,boolean ambientOcclusion){
            begin(world,position,state);this.original=original;this.forceOpaque=forceOpaque;this.packLayer=packLayer;this.ambientOcclusion=ambientOcclusion;
        }
        @Override public void put(float x,float y,float z,BakedQuad quad,QuadInstance instance){
            if(capture.valid)try{capture(x,y,z,quad,instance);}
            catch(RuntimeException|LinkageError failure){capture.invalidate(failure);}
            original.put(x,y,z,quad,instance);
        }
        private void capture(float x,float y,float z,BakedQuad quad,QuadInstance instance){
            read();
            var material=quad.materialInfo();var direction=quad.direction().getUnitVec3f();
            var context=new Context(SourceKind.BLOCK,block,block,Optional.empty(),bx,by,bz,sprite(material.sprite()),
                    layer(material.layer()),forceOpaque?Layer.SOLID:layer(packLayer!=null?packLayer:material.layer()),number(material.tintIndex()),emission,
                    number(material.lightEmission()),number(material.flags()),face(quad.direction()),face(Models.shading(material)));
            capture.builder.appendTranslated(context,x,y,z,new QuadSource(){
                public float x(int i){return quad.position(i).x();}public float y(int i){return quad.position(i).y();}public float z(int i){return quad.position(i).z();}
                public long packedUv(int i){return Long.rotateLeft(quad.packedUV(i), 32);}public int argb(int i){return Models.color(instance,i);}
                public int emittedLight(int i){return instance.getLightCoordsWithEmission(i,material.lightEmission());}
                public OptionalInt overlayCoords(){return overlay(instance.overlayCoords());}
                public Optional<TerrainLightingSnapshot> lightingInputs(){
                    if(capture.partAo.isEmpty()||capture.tintOverridden.isEmpty()||capture.nativeTint.isEmpty())throw new IllegalStateException("Actual model part AO/tint registration provenance was not captured");
                    var policy=TerrainLightingSnapshot.captureBiomePolicy(world,position,material.tintIndex()!=-1,
                            LegacyTerrainLighting.blockProvider(block.registryId(),capture.tintOverridden.orElseThrow()));
                    var biome=policy.samplesVertices()?corners(policy,quad):CORNERS.get(quad);
                    if(biome==null)CORNERS.put(quad,biome=corners(policy,quad));
                    // What glows is lit fully and has no shade.
                    var smooth=Glow.any()&&Glow.glows(quad)?NO:capture.partAo;
                    return Optional.of(new TerrainLightingSnapshot(light,ambientOcclusion,smooth,capture.cullFace,capture.tintOverridden,capture.nativeTint,biome,policy,Optional.empty()));
                }
                public boolean hasNormal(int i){return true;}
                public float normalX(int i){return direction.x();}public float normalY(int i){return direction.y();}public float normalZ(int i){return direction.z();}
            });
        }
    }
    /** Fabric's renderer writes the blocks of a section to the first output it opens during the compile. */
    public static Consumer<Object> fabricOutput(Consumer<Object> output){
        var capture=CURRENT.get();if(capture==null||!capture.valid||capture.fabric!=null)return output;
        capture.fabric=new FabricCapture();
        return quad->{output.accept(quad);fabricQuad(capture,(FabricQuad)quad);};
    }
    public static void fabricFace(FabricQuad quad,boolean ambientOcclusion,boolean emissive,boolean enhancedShade,boolean tintOverridden){
        var capture=CURRENT.get();if(capture==null||!capture.valid||!capture.blockActive||capture.fabric==null)return;
        beginBlockTint(quad.tintIndex(),tintOverridden);
        modelPart(ambientOcclusion,quad.cullFace());
        capture.fabric.read(quad,emissive,enhancedShade);
    }
    private static void fabricQuad(Capture capture,FabricQuad quad){
        if(!capture.valid||!capture.blockActive)return;
        try{
            var face=capture.fabric;if(!face.pending)throw new IllegalStateException("Fabric emitted a block face without lighting it");
            face.pending=false;
            var source=capture.source;source.read();var at=source.position;var block=source.block;var light=quad.lightFace();var normal=light.getUnitVec3f();
            var declared=layer(quad.chunkLayer());
            var context=new Context(SourceKind.MESH,block,block,Optional.empty(),at.getX(),at.getY(),at.getZ(),Optional.empty(),
                    declared,capture.packLayer!=null?layer(capture.packLayer):declared,number(quad.tintIndex()),source.emission,
                    number(face.emission),OptionalInt.empty(),face(light),face(quad.shadeDirectionOverride()));
            capture.builder.append(context,new QuadSource(){
                public float x(int i){return quad.x(i);}public float y(int i){return quad.y(i);}public float z(int i){return quad.z(i);}
                public long packedUv(int i){return packUv(quad.u(i),quad.v(i));}public int argb(int i){return quad.color(i);}public int emittedLight(int i){return quad.lightmap(i);}
                public OptionalInt overlayCoords(){return NO_OVERLAY;}
                public Optional<TerrainLightingSnapshot> lightingInputs(){
                    if(capture.nativeTint.isEmpty())throw new IllegalStateException("The tint of a Fabric block face was not captured");
                    var policy=TerrainLightingSnapshot.captureBiomePolicy(source.world,at,quad.tintIndex()!=-1,
                            LegacyTerrainLighting.blockProvider(block.registryId(),capture.tintOverridden.orElseThrow()));
                    var biome=source.biomes(policy,face.x,face.y,face.z);
                    return Optional.of(new TerrainLightingSnapshot(source.light,capture.ambientOcclusion,capture.partAo,capture.cullFace,
                            capture.tintOverridden,capture.nativeTint,biome,policy,Optional.empty(),face.colors(),face.enhancedShade));
                }
                public boolean hasNormal(int i){return true;}
                public float normalX(int i){return normal.x();}public float normalY(int i){return normal.y();}public float normalZ(int i){return normal.z();}
            });
        }catch(RuntimeException|LinkageError failure){capture.invalidate(failure);}
    }
    public static void endBlock(){var capture=CURRENT.get();if(capture!=null){capture.beginBlock();capture.blockActive=false;}}
    public static void modelPart(boolean ambientOcclusion,Direction actualCullFace){var capture=CURRENT.get();if(capture!=null&&capture.valid&&capture.blockActive){capture.partAo=flag(ambientOcclusion);capture.cullFace=face(actualCullFace);}}
    public static void beginBlockTint(int actualTintIndex,boolean actualProviderOverridden){var capture=CURRENT.get();if(capture!=null&&capture.valid&&capture.blockActive){capture.nativeTint=actualTintIndex==-1?UNTINTED:OptionalInt.empty();capture.tintOverridden=flag(actualProviderOverridden);}}
    public static void blockTint(int actualTint){var capture=CURRENT.get();if(capture!=null&&capture.valid&&capture.blockActive)capture.nativeTint=OptionalInt.of(actualTint);}
    public static void fluid(FluidRenderer renderer,BlockAndTintGetter world,BlockPos position,FluidRenderer.Output output,BlockState block,FluidState fluid,boolean ambientOcclusion){
        var capture=CURRENT.get();
        if(capture!=null&&capture.valid&&capture.fluid!=null)capture.invalidate(new IllegalStateException("A fluid was drawn inside of another one"));
        if(capture==null||!capture.valid){renderer.tesselate(world,position,output,block,fluid);return;}
        try{
            capture.fluid=capture.fluidOutput.begin(world,position,block,fluid,ambientOcclusion);
            Models.fluid(renderer,world,position,layer->capture.fluid.layer=layer,output,block,fluid);
            if(capture.fluid.vertices!=0)capture.invalidate(new IllegalStateException("Fluid emission ended inside a quad"));
        }finally{capture.fluid=null;}
    }
    public static void fluidTintSource(boolean present){var capture=CURRENT.get();if(capture!=null&&capture.valid&&capture.fluid!=null)capture.fluid.tint=present?OptionalInt.empty():UNTINTED;}
    public static void fluidTint(int actualTint){var capture=CURRENT.get();if(capture!=null&&capture.valid&&capture.fluid!=null)capture.fluid.tint=OptionalInt.of(actualTint);}
    public static void fluidSprite(TextureAtlasSprite sprite){var capture=CURRENT.get();if(capture!=null&&capture.valid&&capture.fluid!=null)capture.fluid.sprite=sprite;}
    public static void beginFluidFace(float[] x,float[] y,float[] z,boolean doubleSided){
        var capture=CURRENT.get();if(capture==null||!capture.valid||capture.fluid==null)return;
        try{var fluid=capture.fluid;if(fluid.face!=null||fluid.vertices!=0)throw new IllegalStateException("Actual fluid face capture must not nest");fluid.read();fluid.face=new FluidFaceCapture(fluid,x,y,z,doubleSided);}
        catch(RuntimeException|LinkageError failure){capture.invalidate(failure);}
    }
    public static void endFluidFace(){
        var capture=CURRENT.get();if(capture==null||!capture.valid||capture.fluid==null)return;
        try{var fluid=capture.fluid;var face=Objects.requireNonNull(fluid.face,"Actual fluid face scope is missing");
            if(fluid.vertices!=0||face.emitted!=(face.doubleSided?2:1))throw new IllegalStateException("Actual fluid face emitted a different front/back topology");fluid.face=null;}
        catch(RuntimeException|LinkageError failure){capture.invalidate(failure);}
    }
    public static void fluidVertex(float x,float y,float z,int color,float u,float v,int light){
        var capture=CURRENT.get();if(capture==null||!capture.valid||capture.fluid==null)return;
        try{
            var fluid=capture.fluid;int i=fluid.vertices;fluid.x[i]=x;fluid.y[i]=y;fluid.z[i]=z;fluid.uv[i]=packUv(u,v);fluid.colors[i]=color;fluid.light[i]=light;
            if(++fluid.vertices==4){
                if(fluid.layer==null||fluid.sprite==null)throw new IllegalStateException("Fluid vertex lacks actual chosen layer/sprite");
                var context=new Context(SourceKind.FLUID,fluid.source.block,fluid.material,Optional.of(fluid.fluid),fluid.bx,fluid.by,fluid.bz,
                        sprite(fluid.sprite),layer(fluid.layer),layer(fluid.layer),OptionalInt.empty(),fluid.source.emission,
                        OptionalInt.empty(),OptionalInt.empty(),Optional.empty(),Optional.empty());
                capture.builder.append(context,fluid);fluid.vertices=0;Objects.requireNonNull(fluid.face,"Actual fluid face scope is missing").emitted++;
            }
        }catch(RuntimeException|LinkageError failure){capture.invalidate(failure);}
    }
    // Many faces share these descriptions, so each is made once. Equal blocks get the same State object.
    private static final OptionalInt[] NUMBERS=java.util.stream.IntStream.range(-1,255).mapToObj(OptionalInt::of).toArray(OptionalInt[]::new);
    private static final OptionalInt UNTINTED=number(-1),NO_OVERLAY=OptionalInt.of(OverlayTexture.NO_OVERLAY);
    /** The corners of model faces that take no biome colors of their own; the model shares each face between all its blocks. */
    private static final Map<BakedQuad,List<TerrainLightingSnapshot.BiomeVertex>> CORNERS=new MapMaker().weakKeys().makeMap();
    private static final Optional<Boolean> YES=Optional.of(true),NO=Optional.of(false);
    private static final List<Optional<String>> FACES=Stream.of(Direction.values()).map(direction->Optional.of(direction.name())).toList();
    private static final Layer[] LAYERS=Stream.of(ChunkSectionLayer.values()).map(layer->Layer.valueOf(layer.name())).toArray(Layer[]::new);
    private static final Map<StateHolder<?,?>,State> STATES=new ConcurrentHashMap<>();
    private static final Map<TextureAtlasSprite,Optional<Sprite>> SPRITES=new MapMaker().weakKeys().makeMap();
    private static OptionalInt number(int value){return value>=-1&&value<NUMBERS.length-1?NUMBERS[value+1]:OptionalInt.of(value);}
    private static OptionalInt overlay(int coords){return coords==OverlayTexture.NO_OVERLAY?NO_OVERLAY:OptionalInt.of(coords);}
    private static Optional<Boolean> flag(boolean value){return value?YES:NO;}
    private static Optional<String> face(Direction direction){return direction==null?Optional.empty():FACES.get(direction.ordinal());}
    private static Optional<Sprite> sprite(TextureAtlasSprite sprite){
        return SPRITES.computeIfAbsent(sprite,unused->{var contents=sprite.contents();return Optional.of(new Sprite(sprite.atlasLocation().toString(),contents.name().toString(),
                sprite.getU0(),sprite.getU1(),sprite.getV0(),sprite.getV1(),contents.width(),contents.height(),sprite.isAnimated()));});
    }
    private static Layer layer(ChunkSectionLayer layer){return LAYERS[layer.ordinal()];}
    static State state(BlockState state){
        var known=STATES.get(state);return known!=null?known:STATES.computeIfAbsent(state,unused->state(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(),state));
    }
    private static State fluidState(FluidState state){
        var known=STATES.get(state);return known!=null?known:STATES.computeIfAbsent(state,unused->state(BuiltInRegistries.FLUID.getKey(state.getType()).toString(),state));
    }
    private static State state(String registryId,StateHolder<?,?> state){
        var values=new TreeMap<String,String>();for(var property:state.getProperties())values.put(property.getName(),property(state,property));return new State(registryId,values);
    }
    private static <T extends Comparable<T>> String property(StateHolder<?,?> state,Property<T> property){return property.getName(state.getValue(property));}
    private static void failed(Throwable failure){
        String reason=failure.getClass().getSimpleName()+": "+failure.getMessage();
        if(FAILURE.compareAndSet(null,reason))LoggerFactory.getLogger("protium").warn("Actual terrain input capture unavailable: {}",reason);
    }
    private static final class Capture {
        final Builder builder;boolean valid=true,blockActive,ambientOcclusion;FluidCapture fluid;BlockSource source;ChunkSectionLayer packLayer;FabricCapture fabric;Optional<Boolean> partAo=Optional.empty(),tintOverridden=Optional.empty();Optional<String> cullFace=Optional.empty();OptionalInt nativeTint=OptionalInt.empty();
        private GameTerrainLightSamples.Section light;final BlockOutput output=new BlockOutput(this);final FluidCapture fluidOutput=new FluidCapture(this);
        Capture(Builder builder){this.builder=builder;}
        void beginBlock(){blockActive=true;partAo=Optional.empty();cullFace=Optional.empty();tintOverridden=Optional.empty();nativeTint=OptionalInt.empty();}
        GameTerrainLightSamples.Section light(BlockAndTintGetter world,BlockPos position){
            if(light==null||!light.holds(world,position))light=new GameTerrainLightSamples.Section(world,position);
            return light;
        }
        void invalidate(Throwable failure){valid=false;builder.cancel();failed(failure);}
    }
    /** The latest face of Fabric's renderer as its model gave it, in the block's own coordinates. */
    private static final class FabricCapture {
        final float[] x=new float[4],y=new float[4],z=new float[4];final int[] color=new int[4];int emission;boolean pending,enhancedShade;
        void read(FabricQuad quad,boolean emissive,boolean enhancedShade){
            for(int i=0;i<4;i++){x[i]=quad.x(i);y[i]=quad.y(i);z[i]=quad.z(i);color[i]=quad.color(i);}
            emission=emissive?15:LightCoordsUtil.block(quad.lightmap(0));this.enhancedShade=enhancedShade;pending=true;
        }
        /** Models can color their faces themselves; most are white. */
        Optional<List<Integer>> colors(){
            return (color[0]&color[1]&color[2]&color[3])==-1?Optional.empty():Optional.of(List.of(color[0],color[1],color[2],color[3]));
        }
    }
    /** What every face of one block shares. */
    private static class BlockSource {
        final Capture capture;BlockAndTintGetter world;int bx,by,bz;BlockState state;
        BlockPos position;State block;int emission;GameTerrainLightSamples.Field light;
        BlockSource(Capture capture){this.capture=capture;}
        /** The game moves {@code position} on to the next block. */
        final BlockSource begin(BlockAndTintGetter world,BlockPos position,BlockState state){
            this.world=world;this.state=state;bx=position.getX();by=position.getY();bz=position.getZ();light=null;return this;
        }
        final void read(){
            if(light!=null)return;
            position=new BlockPos(bx,by,bz);block=state(state);emission=state.getLightEmission();light=capture.light(world,position).around(position,state);
        }
        final TerrainLightingSnapshot.BiomeVertex biome(TerrainLightingSnapshot.BiomePolicy policy,float x,float y,float z){
            return TerrainLightingSnapshot.captureBiome(capture.light(world,position),position,policy,x,y,z);
        }
        final List<TerrainLightingSnapshot.BiomeVertex> corners(TerrainLightingSnapshot.BiomePolicy policy,BakedQuad quad){
            Vector3fc a=quad.position(0),b=quad.position(1),c=quad.position(2),d=quad.position(3);
            return List.of(biome(policy,a.x(),a.y(),a.z()),biome(policy,b.x(),b.y(),b.z()),biome(policy,c.x(),c.y(),c.z()),biome(policy,d.x(),d.y(),d.z()));
        }
        final List<TerrainLightingSnapshot.BiomeVertex> biomes(TerrainLightingSnapshot.BiomePolicy policy,float[] x,float[] y,float[] z){
            return List.of(biome(policy,x[0],y[0],z[0]),biome(policy,x[1],y[1],z[1]),biome(policy,x[2],y[2],z[2]),biome(policy,x[3],y[3],z[3]));
        }
    }
    /** The fluid of the block at hand; like {@link BlockOutput} one object serves a section. */
    private static final class FluidCapture implements QuadSource {
        int bx,by,bz;final BlockSource source;State material,fluid;int vertices;ChunkSectionLayer layer;TextureAtlasSprite sprite;
        TerrainLightingSnapshot.BiomePolicy biomePolicy;boolean ambientOcclusion,waterTag;OptionalInt tint;FluidFaceCapture face;
        FluidState nativeFluid;
        final float[] x=new float[4],y=new float[4],z=new float[4];final long[] uv=new long[4];final int[] colors=new int[4],light=new int[4];
        FluidCapture(Capture capture){source=new BlockSource(capture);}
        FluidCapture begin(BlockAndTintGetter world,BlockPos position,BlockState block,FluidState fluid,boolean ambientOcclusion){
            bx=position.getX();by=position.getY();bz=position.getZ();source.begin(world,position,block);
            nativeFluid=fluid;this.ambientOcclusion=ambientOcclusion;waterTag=fluid.is(FluidTags.WATER);
            material=this.fluid=null;layer=null;sprite=null;biomePolicy=null;face=null;tint=OptionalInt.empty();vertices=0;return this;
        }
        /** Before the first face; fluid inside a body of fluid has none. */
        void read(){
            if(fluid!=null)return;
            source.read();material=state(nativeFluid.createLegacyBlock());fluid=fluidState(nativeFluid);
            biomePolicy=TerrainLightingSnapshot.captureBiomePolicy(source.world,source.position,true,LegacyTerrainLighting.fluidProvider(fluid.registryId()));
        }
        public float x(int i){return x[i];}public float y(int i){return y[i];}public float z(int i){return z[i];}
        public long packedUv(int i){return uv[i];}public int argb(int i){return colors[i];}public int emittedLight(int i){return light[i];}
        public OptionalInt overlayCoords(){return NO_OVERLAY;}
        public Optional<TerrainLightingSnapshot> lightingInputs(){
            if(tint.isEmpty())throw new IllegalStateException("Actual fluid tint provenance was not captured");
            int left=SectionPos.sectionRelative(bx),down=SectionPos.sectionRelative(by),back=SectionPos.sectionRelative(bz);
            var biome=List.of(vertex(0,left,down,back),vertex(1,left,down,back),vertex(2,left,down,back),vertex(3,left,down,back));
            var actualFace=Objects.requireNonNull(face,"Actual fluid face scope is missing");
            if(actualFace.emitted>(actualFace.doubleSided?1:0))throw new IllegalStateException("Actual fluid face emitted extra quads");
            return Optional.of(new TerrainLightingSnapshot(source.light,ambientOcclusion,Optional.empty(),Optional.empty(),Optional.empty(),tint,biome,biomePolicy,
                    Optional.of(new TerrainLightingSnapshot.FluidFace(actualFace.lightFace,actualFace.front,actualFace.emitted==1,waterTag,
                            actualFace.exposure.includes(actualFace.emitted==1), actualFace.additionalShadowBack))));
        }
        private TerrainLightingSnapshot.BiomeVertex vertex(int i,int left,int down,int back){return source.biome(biomePolicy,x[i]-left,y[i]-down,z[i]-back);}
        public boolean hasNormal(int i){return true;}public float normalX(int i){return 0;}public float normalY(int i){return 1;}public float normalZ(int i){return 0;}
    }
    private static final class FluidFaceCapture {
        final List<TerrainLightingSnapshot.ModelPoint> front;final String lightFace;final boolean doubleSided;
        final ShadowFluidTopExposure.Exposure exposure;final boolean additionalShadowBack;int emitted;
        FluidFaceCapture(FluidCapture fluid,float[] x,float[] y,float[] z,boolean doubleSided){
            if(x.length!=4||y.length!=4||z.length!=4)throw new IllegalArgumentException("Actual fluid front requires four vertices");
            this.doubleSided=doubleSided;var points=new ArrayList<TerrainLightingSnapshot.ModelPoint>(4);var normalPoints=new ArrayList<TerrainLightInterpolation.Point>(4);
            for(int i=0;i<4;i++){float mx=x[i]-SectionPos.sectionRelative(fluid.bx),my=y[i]-SectionPos.sectionRelative(fluid.by),mz=z[i]-SectionPos.sectionRelative(fluid.bz);
                points.add(new TerrainLightingSnapshot.ModelPoint(mx,my,mz));normalPoints.add(new TerrainLightInterpolation.Point(mx,my,mz,0));}
            front=List.copyOf(points);int normal=TerrainLightInterpolation.faceNormal(normalPoints);
            if(x[0]==x[1]&&x[0]==x[2]&&x[0]==x[3]&&(byte)normal!=0)lightFace=((byte)normal>0?Direction.EAST:Direction.WEST).name();
            else if(z[0]==z[1]&&z[0]==z[2]&&z[0]==z[3]&&(byte)(normal>>>16)!=0)lightFace=((byte)(normal>>>16)>0?Direction.SOUTH:Direction.NORTH).name();
            else if((byte)(normal>>>8)!=0)lightFace=((byte)(normal>>>8)>0?Direction.UP:Direction.DOWN).name();
            else throw new IllegalArgumentException("Actual fluid front face has no defined lighting direction");
            boolean shadowTop=SHADOW_RASTER&&lightFace.equals(Direction.UP.name());
            exposure=shadowTop&&fluid.nativeFluid.isSource()
                    ?ShadowFluidTopExposure.capture(fluid.source.world,fluid.source.position,fluid.nativeFluid):ShadowFluidTopExposure.Exposure.BOTH;
            additionalShadowBack=shadowTop&&!doubleSided&&exposure==ShadowFluidTopExposure.Exposure.BOTH;
        }
    }
    public record CapturedMesh(Packet packet,ShadowTerrainMesh shadow) implements AutoCloseable {
        public CapturedMesh {if((packet==null)==(shadow==null))throw new IllegalArgumentException("Expected one terrain capture representation");}
        Generation generation(){return packet!=null?packet.generation():shadow.generation();}
        @Override public void close(){if(packet!=null)packet.close();}
    }
    private static final ChunkSectionLayer[] NATIVE_LAYERS=java.util.Arrays.stream(Layer.values()).map(layer->ChunkSectionLayer.valueOf(layer.name())).toArray(ChunkSectionLayer[]::new);
    public static final class MeshBinding implements AutoCloseable {
        private final CompiledSectionMesh mesh;private final CapturedMesh captured;private final AtomicBoolean closed=new AtomicBoolean();
        private volatile Publication publication;private volatile boolean misplaced;
        /** What the terrain store on the GPU keeps for this mesh. Render thread only. */
        private Object stored;
        public Object stored(){return stored;}
        public void stored(Object section){stored=section;}
        /** Null for a section of the game. */
        private final FarPlacement placement;
        public MeshBinding(CompiledSectionMesh mesh,CapturedMesh captured){this.mesh=Objects.requireNonNull(mesh);this.captured=Objects.requireNonNull(captured);placement=null;}
        private MeshBinding(ShadowTerrainMesh mesh,FarPlacement placement){this.mesh=null;captured=new CapturedMesh(null,mesh);this.placement=Objects.requireNonNull(placement);}
        public FarPlacement placement(){return placement;}
        /** Blocks from the corner of the section to the origin of the vertices, to the east and south. */
        public int shift(){return placement==null?0:placement.shift();}
        public Packet packet(){requireLive();return Objects.requireNonNull(captured.packet(),"Expected the full terrain capture");}
        public boolean sceneLayerReady(Layer layer) {
            requireLive();
            if(placement!=null)return shadowMesh().sceneQuadCount(layer)!=0;
            var nativeLayer = NATIVE_LAYERS[layer.ordinal()];
            return shadowMesh().sceneQuadCount(layer) != 0
                    && mesh.isVertexBufferUploaded(nativeLayer) && mesh.isIndexBufferUploaded(nativeLayer);
        }
        public int shadowQuadCount(Layer layer){requireLive();return Objects.requireNonNull(captured.shadow()).quadCount(layer);}
        public ShadowTerrainMesh shadowMesh(){requireLive();return Objects.requireNonNull(captured.shadow(),"Expected a compact shadow terrain capture");}
        public Generation generation(){return captured.generation();}
        public Optional<Publication> publication(){requireLive();return Optional.ofNullable(publication);}
        /** The mesh belongs to a place its section has left; the game has no mesh yet for the new place. */
        public boolean misplaced(){return misplaced;}
        public boolean closed(){return closed.get();}
        private synchronized void publish(SectionRenderDispatcher dispatcher,BlockPos origin){
            requireLive();var g=generation();
            // The game can finish uploading a cancelled compile after it moved the section elsewhere. That mesh belongs to the
            // old place, so it stays unpublished until the rebuild for the new place replaces it.
            if(origin.getX()!=g.sectionX()*16||origin.getY()!=g.sectionY()*16||origin.getZ()!=g.sectionZ()*16){misplaced=true;STALE.increment();return;}
            var next=new Publication(dispatcher,origin.getX(),origin.getY(),origin.getZ());
            if(publication!=null){if(!publication.equals(next))throw new IllegalStateException("A terrain generation was published under another owner/origin");return;}
            publication=next;PUBLICATIONS.increment();if(PROBE&&probeTarget!=null){if(!PUBLISHED.offer(this)){PUBLISHED.poll();PUBLISHED.offer(this);}}
        }
        public void withDraw(Layer layer,MinecraftFrameInputs.Snapshot frame,Consumer<Draw> consumer){
            Objects.requireNonNull(consumer);requireLive();var published=Objects.requireNonNull(publication,"Mesh was not published after native upload callbacks");
            published.dispatcher().lock();Draw draw=null;
            try{draw=acquire(layer,frame);consumer.accept(draw);}
            finally{if(draw!=null)draw.active=false;published.dispatcher().unlock();}
        }
        private Draw acquire(Layer layer,MinecraftFrameInputs.Snapshot frame){
            RenderSystem.assertOnRenderThread();GameInputDispatch.requireActive(frame);requireLive();
            var published=Objects.requireNonNull(publication,"Mesh was not published after native upload callbacks");
            if(epoch(Minecraft.getInstance().level)!=generation().worldEpoch())throw new IllegalStateException("Terrain generation belongs to another actual client world");
            var nativeLayer=ChunkSectionLayer.valueOf(layer.name());var draw=mesh.getSectionDraw(nativeLayer);
            if(draw==null||!mesh.isVertexBufferUploaded(nativeLayer)||!mesh.isIndexBufferUploaded(nativeLayer))throw new IllegalStateException("Terrain layer has no fully uploaded native draw");
            var slice=published.dispatcher().getRenderSectionSlice(mesh,nativeLayer);
            if(slice==null)throw new IllegalStateException("Terrain layer allocation is no longer live");
            int quadCount=captured.shadow()!=null?captured.shadow().nativeQuadCount(layer):packet().quads(layer).size();
            int vertexBytes=Math.multiplyExact(quadCount,QUAD_BYTES);
            if(quadCount*6!=draw.indexCount())throw new IllegalStateException("Published terrain index count differs from its captured layer");
            return new Draw(this,frame,layer,slice,draw,vertexBytes,published.originX(),published.originY(),published.originZ());
        }
        private void requireLive(){if(closed.get()||captured.packet()!=null&&captured.packet().closed())throw new IllegalStateException("Terrain mesh input generation is released");}
        @Override public void close(){if(closed.compareAndSet(false,true)){PUBLISHED.remove(this);captured.close();RELEASED.increment();}}
    }
    public record Publication(SectionRenderDispatcher dispatcher,int originX,int originY,int originZ){}
    /** Borrowed native buffers are valid only in this active world-input phase and live mesh generation. */
    public static final class Draw {
        private final MeshBinding owner;private final MinecraftFrameInputs.Snapshot frame;private final Layer layer;
        private final SectionRenderDispatcher.RenderSectionBufferSlice nativeBuffers;private final SectionMesh.SectionDraw nativeDraw;
        private final int vertexBytes,originX,originY,originZ;private final Thread thread=Thread.currentThread();private boolean active=true;
        private Draw(MeshBinding owner,MinecraftFrameInputs.Snapshot frame,Layer layer,SectionRenderDispatcher.RenderSectionBufferSlice buffers,
                     SectionMesh.SectionDraw draw,int bytes,int x,int y,int z){this.owner=owner;this.frame=frame;this.layer=layer;nativeBuffers=buffers;nativeDraw=draw;vertexBytes=bytes;originX=x;originY=y;originZ=z;}
        public void validate(){if(!active||Thread.currentThread()!=thread)throw new IllegalStateException("Borrowed terrain draw escaped its locked input scope");GameInputDispatch.requireActive(frame);owner.requireLive();}
        public MeshBinding owner(){validate();return owner;}
        public MinecraftFrameInputs.Snapshot frame(){validate();return frame;}
        public Layer layer(){validate();return layer;}
        public SectionRenderDispatcher.RenderSectionBufferSlice nativeBuffers(){validate();return nativeBuffers;}
        public SectionMesh.SectionDraw nativeDraw(){validate();return nativeDraw;}
        public int vertexBytes(){validate();return vertexBytes;}
        public ShadowTerrainMesh shadowMesh(){validate();return Objects.requireNonNull(owner.captured.shadow(),"Expected a compact shadow terrain capture");}
        public int originX(){validate();return originX;}public int originY(){validate();return originY;}public int originZ(){validate();return originZ;}
        public double cameraRelativeOriginX(){validate();return originX-frame.cameraX();}
        public double cameraRelativeOriginY(){validate();return originY-frame.cameraY();}
        public double cameraRelativeOriginZ(){validate();return originZ-frame.cameraZ();}
    }
    public static void published(SectionMesh mesh,SectionRenderDispatcher dispatcher,BlockPos origin){
        if(!ENABLED||!(mesh instanceof TerrainMeshOwner owner))return;
        var binding=owner.unifiedRenderer$terrainInputs();if(binding==null)return;
        try{binding.publish(dispatcher,origin);}catch(RuntimeException|LinkageError failure){binding.close();failed(failure);}
    }
    /** Probe-only handoff; ordinary runtime accesses bindings directly through actual mesh owners. */
    public static MeshBinding pollPublishedForProbe(){if(!PROBE)throw new IllegalStateException("Terrain probe is disabled");return PUBLISHED.poll();}
}
