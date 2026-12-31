package dev.unifiedrenderer.integration.scene;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.integration.GameRenderedEnvironment;
import dev.unifiedrenderer.integration.GameShaderEnvironment;
import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.RendererDiagnostics;
import dev.unifiedrenderer.integration.ShaderPacks;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.runtime.BlockMaterialPlan;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Explicit selected-input session. Owns configuration/cache only, never a game or GPU resource. */
public final class SceneInputSession {
    public static final String PACK_PATH_PROPERTY="unifiedrenderer.scenePackPath";
    public static final String SETTINGS_PATH_PROPERTY="unifiedrenderer.scenePackSettings";
    public static final String MACROS_PATH_PROPERTY="unifiedrenderer.scenePackMacros";
    /** Detached actual native block state/tags, first-match plan result and exact fluid entity flag. */
    public record Resolved(BlockMaterialPlan.State state,BlockMaterialPlan.Resolution resolution,
                           BlockMaterialPlan.Entity entity) {
        public Resolved {Objects.requireNonNull(state);Objects.requireNonNull(resolution);Objects.requireNonNull(entity);}
    }
    private record Cached(BlockMaterialPlan.State state,BlockMaterialPlan.Resolution resolution){}
    private static final class Installed {
        final SelectedSceneInputConfig.Config config;
        final SavedShaderOptions environment;
        final int nativeStateBound;
        final long generation;
        final ConcurrentHashMap<BlockState,Cached> materials=new ConcurrentHashMap<>();
        final Map<Block,net.minecraft.client.renderer.chunk.ChunkSectionLayer> layers;
        Installed(SelectedSceneInputConfig.Config config,SavedShaderOptions environment,long generation){
            this.config=config;this.environment=environment;this.generation=generation;nativeStateBound=Block.BLOCK_STATE_REGISTRY.size();
            if(nativeStateBound<=0)throw new IllegalStateException("Actual native block-state registry is not populated");
            layers=resolveLayers(config.materialPlan());
        }
    }
    private static volatile Installed installed;
    private static volatile boolean attempted,requested;
    private static volatile String failureReason;
    private static volatile ShaderPacks.Selected selected;
    private static volatile Map<String,String> requestedPaths=Map.of();
    private static long generation;
    private SceneInputSession(){}

    /** After a resource reload: reads the selected files again and replaces the session only if their content changed. */
    public static void reinstall(){
        attempted=false;ensureInstalled();
    }

    /** Run once from the actual client render-thread iteration hook; absent explicit paths are a no-op. */
    public static void ensureInstalled(){
        if(attempted)return;
        String pack=System.getProperty(PACK_PATH_PROPERTY),settings=System.getProperty(SETTINGS_PATH_PROPERTY),macros=System.getProperty(MACROS_PATH_PROPERTY);
        if(pack==null&&settings==null&&macros==null&&!RenderMode.CURRENT.rendersNatively())return;
        if(RenderMode.CURRENT==RenderMode.PLAY&&!RendererDiagnostics.vulkan())return;
        requested=true;attempted=true;
        var paths=new TreeMap<String,String>();
        if(pack!=null)paths.put(PACK_PATH_PROPERTY,pack);if(settings!=null)paths.put(SETTINGS_PATH_PROPERTY,settings);if(macros!=null)paths.put(MACROS_PATH_PROPERTY,macros);
        requestedPaths=Collections.unmodifiableMap(paths);
        try{
            RenderSystem.assertOnRenderThread();
            ShaderPacks.Selected chosen=null;
            if(RenderMode.CURRENT==RenderMode.PLAY){
                chosen=ShaderPacks.selected().orElse(null);
                if(chosen==null){selected=null;withoutPack();return;}
                pack=chosen.pack().toString();settings=chosen.options().toString();
            }
            boolean inProcess=RenderMode.CURRENT.rendersNatively();
            if(pack==null||pack.isBlank()||settings==null||settings.isBlank()||!inProcess&&(macros==null||macros.isBlank()))
                throw new IllegalArgumentException("Selected scene inputs require explicit scenePackPath/scenePackSettings paths, and scenePackMacros for a replay");
            // Native frames never read the recorded macros; a capture compares them afterwards (PlanWitness).
            var environment=inProcess?GameShaderEnvironment.read(Path.of(pack),dev.unifiedrenderer.shader.runtime.PackDimension.OVERWORLD):SavedShaderOptions.read(Path.of(macros));
            SelectedSceneInputConfig.Config config;
            try{config=SelectedSceneInputConfig.load(Path.of(pack),Path.of(settings),environment);}
            catch(SelectedSceneInputConfig.RejectedOptions rejected){
                if(chosen==null||paths.containsKey(SETTINGS_PATH_PROPERTY))throw rejected;
                LoggerFactory.getLogger("protium").warn("The shader pack does not allow some saved options, which stay at its own values: {}",rejected.getMessage());
                chosen=ShaderPacks.withoutInvalid(chosen);
                config=SelectedSceneInputConfig.load(chosen.pack(),chosen.options(),environment);
            }
            selected=chosen;
            var before=installed;
            if(before!=null&&before.config.sourceHashes().equals(config.sourceHashes())&&before.environment.values().equals(environment.values()))return;
            if(!config.materialPlan().ready())throw new IllegalStateException("Actual selected material plan is unavailable");
            long next=Math.incrementExact(generation);Installed complete=new Installed(config,environment,next);
            GameRenderedEnvironment.install(config.settings(),config.dimensionSunPaths(),config.endFlashShadows(),GameRenderedEnvironment.LifecycleOwner.INPUT_CONTEXTS);
            generation=next;installed=complete;failureReason=null;
            dev.unifiedrenderer.integration.plain.PlainTerrain.use(false);
            // Sections meshed before this used the model layers or those of the earlier settings; mesh them again, as F3+A does.
            // resetLevelRenderData alone drops the section list without a new one, and the next frame of the game fails on it.
            var client=net.minecraft.client.Minecraft.getInstance();
            if(client.level!=null)client.levelExtractor.allChanged();
        }catch(IOException|RuntimeException|LinkageError|AssertionError failure){
            refuse(failure);
            LoggerFactory.getLogger("protium").warn("Selected scene inputs are unavailable; vanilla rendering continues: {}",failureReason);
        }
    }

    /** The selected pack is not drawn: from now on it is as if none was selected, with the reason kept. */
    public static void refuse(Throwable failure){
        installed=null;failureReason=failure.getClass().getSimpleName()+": "+failure.getMessage();
        try{GameRenderedEnvironment.uninstall();}catch(RuntimeException|LinkageError|AssertionError cleanup){failure.addSuppressed(cleanup);}
        if(RenderMode.CURRENT==RenderMode.PLAY){selected=null;plainTerrain();}
    }

    /** No pack is selected: the game's own look, drawn faster. */
    private static void withoutPack(){
        RenderSystem.assertOnRenderThread();
        failureReason=null;
        if(installed!=null){installed=null;generation=Math.incrementExact(generation);GameRenderedEnvironment.uninstall();}
        plainTerrain();
    }
    private static void plainTerrain(){
        if(!dev.unifiedrenderer.integration.plain.PlainTerrain.POSSIBLE||dev.unifiedrenderer.integration.plain.PlainTerrain.active())return;
        dev.unifiedrenderer.integration.plain.PlainTerrain.use(true);
        var client=net.minecraft.client.Minecraft.getInstance();
        if(client.level!=null)client.levelExtractor.allChanged();
    }

    /** Pack layer overrides keyed by actual block; identities absent from the registry (other mods' blocks) are skipped. */
    private static Map<Block,net.minecraft.client.renderer.chunk.ChunkSectionLayer> resolveLayers(BlockMaterialPlan plan){
        if(!LAYER_OVERRIDES)return Map.of();
        var layers=new IdentityHashMap<Block,net.minecraft.client.renderer.chunk.ChunkSectionLayer>();
        plan.layerOverrides().forEach((id,layer)->{
            var parsed=Identifier.tryParse(id);
            if(parsed!=null)BuiltInRegistries.BLOCK.getOptional(parsed).ifPresent(block->layers.put(block,switch(layer){
                case SOLID->net.minecraft.client.renderer.chunk.ChunkSectionLayer.SOLID;
                // 26.3 has one cutout layer; it is always mipmapped.
                case CUTOUT,CUTOUT_MIPPED->net.minecraft.client.renderer.chunk.ChunkSectionLayer.CUTOUT;
                case TRANSLUCENT->net.minecraft.client.renderer.chunk.ChunkSectionLayer.TRANSLUCENT;
            }));
        });
        return Collections.unmodifiableMap(layers);
    }
    private static final boolean LAYER_OVERRIDES=!"false".equals(System.getProperty("unifiedrenderer.packLayerOverrides"));
    /** The pack's chunk layer for this block, or null to keep the model's own layer. Called on compile threads. */
    public static net.minecraft.client.renderer.chunk.ChunkSectionLayer layerOverride(Block block){
        Installed active=installed;return active==null?null:active.layers.get(block);
    }

    /** Immutable configuration is published only after complete native environment installation. */
    public static Optional<SelectedSceneInputConfig.Config> current(){
        Installed active=installed;return active==null?Optional.empty():Optional.of(active.config);
    }
    /** The macro environment every program of the installed pack compiles with. */
    public static SavedShaderOptions environment(){
        Installed active=installed;
        if(active==null)throw new IllegalStateException("Scene inputs are unavailable: "+failureReason);
        return active.environment;
    }
    public static String failureReason(){return failureReason;}
    /** Pack and options of the installed session while playing. */
    public static ShaderPacks.Selected selected(){return Objects.requireNonNull(selected,"No shader pack is in use");}

    /** Uses the captured material block state, including the actual fluid createLegacyBlock state. */
    public static Resolved resolve(TerrainMeshInputs.Context context){
        Objects.requireNonNull(context,"actual emitted context");
        return resolve(context.materialState(),context.sourceKind()==TerrainMeshInputs.SourceKind.FLUID);
    }
    public static Resolved resolve(TerrainMeshInputs.State captured,boolean fluid){
        Objects.requireNonNull(captured,"actual captured material state");Installed active=requireInstalled();
        Identifier id=Identifier.parse(captured.registryId());
        if(!id.toString().equals(captured.registryId()))throw new IllegalArgumentException("Captured block identity is not canonical");
        Block block=BuiltInRegistries.BLOCK.getOptional(id).orElseThrow(()->new IllegalArgumentException("Captured material block is absent from the actual registry: "+id));
        // A defaulted registry must never turn an unknown captured identifier into minecraft:air.
        if(!id.equals(BuiltInRegistries.BLOCK.getKey(block)))throw new IllegalArgumentException("Actual registry returned another block identity: "+id);
        BlockState actual=exactState(block,captured.properties());
        return resolve(active,actual,fluid);
    }
    /** Uses a canonical state supplied directly by the game render state or block item. */
    public static Resolved resolve(BlockState actual){
        return resolve(requireInstalled(),Objects.requireNonNull(actual),false);
    }
    private static Resolved resolve(Installed active,BlockState actual,boolean fluid){
        int stateId=Block.BLOCK_STATE_REGISTRY.getId(actual);
        if(stateId<0||stateId>=active.nativeStateBound||Block.BLOCK_STATE_REGISTRY.size()!=active.nativeStateBound)
            throw new IllegalStateException("Native state registry changed or actual state is unregistered; refresh the input session cache");
        Cached material=active.materials.computeIfAbsent(actual,state->{
            var tags=new TreeSet<String>();state.getBlock().builtInRegistryHolder().tags().forEach(tag->tags.add(tag.location().toString()));
            var captured=SceneTerrainInputs.state(state);
            var nativeState=new BlockMaterialPlan.State(captured.registryId(),captured.properties(),tags);
            return new Cached(nativeState,active.config.materialPlan().resolve(nativeState));
        });
        // A world change may replace the session meanwhile. The answer still fits the one the caller began with, whose sections are gone.
        if(active.materials.size()>active.nativeStateBound)throw new IllegalStateException("Native material cache exceeded actual registered state count");
        // -1 is permitted only as BlockMaterialPlan's observed unmatched-reference result.
        return new Resolved(material.state(),material.resolution(),material.resolution().entity(fluid));
    }

    /** Actual world-engine lifecycle event; this does not reset the separate rendered timer owner. */
    public static void onLevelEngineUpdate(){
        RenderSystem.assertOnRenderThread();Installed active=installed;
        if(active!=null){long next=Math.incrementExact(generation);Installed replacement=new Installed(active.config,active.environment,next);generation=next;installed=replacement;}
    }
    public static void shutdown(){
        RenderSystem.assertOnRenderThread();installed=null;GameRenderedEnvironment.uninstall();
    }
    private static Installed requireInstalled(){
        Installed active=installed;
        if(active==null)throw new IllegalStateException("Actual selected scene input configuration is unavailable: "+failureReason);
        return active;
    }
    private static BlockState exactState(Block block,Map<String,String> captured){
        var definition=block.getStateDefinition();var names=new TreeSet<String>();
        for(Property<?> property:definition.getProperties())names.add(property.getName());
        if(!names.equals(captured.keySet()))throw new IllegalArgumentException("Captured material properties are not exhaustive for actual block "+BuiltInRegistries.BLOCK.getKey(block));
        // The seed supplies no output defaults: every property is validated and assigned below.
        BlockState state=block.defaultBlockState();
        for(Property<?> property:definition.getProperties())state=assign(state,property,captured.get(property.getName()));
        return state;
    }
    private static <T extends Comparable<T>> BlockState assign(BlockState state,Property<T> property,String captured){
        T actual=property.getValue(captured).orElseThrow(()->new IllegalArgumentException("Captured property value is absent from actual state definition: "+property.getName()+"="+captured));
        if(!property.getName(actual).equals(captured))throw new IllegalArgumentException("Captured property value is not canonical: "+property.getName());
        return state.setValue(property,actual);
    }
}
