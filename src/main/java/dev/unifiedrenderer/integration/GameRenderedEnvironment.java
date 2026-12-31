package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.WorldState;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.inputs.LegacyCelestialInputs;
import dev.unifiedrenderer.integration.inputs.RenderedEnvironmentState;
import dev.unifiedrenderer.integration.inputs.RenderedEnvironmentState.Settings;
import dev.unifiedrenderer.integration.inputs.RenderedEnvironmentState.WorldSample;
import dev.unifiedrenderer.integration.inputs.SceneEnvironmentState;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Actual rendered-frame environment input bridge. INPUT_CONTEXTS models the inspected selected
 * Iris/Euphoria lifecycle only; it creates no shaderpack pipeline. Step2 must install
 * EXTERNAL_PIPELINES and drive the actual pipeline events instead of creating both kinds of token.
 */
public final class GameRenderedEnvironment {
    public enum LifecycleOwner { INPUT_CONTEXTS, EXTERNAL_PIPELINES }
    private record Selection(Settings settings,Map<String,Float> sunPaths,boolean endFlashShadows,LifecycleOwner lifecycle,long sessionId){}
    private static final Set<String> DIMENSIONS=Set.of("minecraft:overworld","minecraft:the_nether","minecraft:the_end");
    private static final Map<String,Object> contexts=new HashMap<>();
    private static final Map<Object,SceneEnvironmentState> sceneStates=new IdentityHashMap<>();
    private static RenderedEnvironmentState state;
    private static Selection selected;
    private static long renderFrameId,sessionId;
    private static Raw raw;
    private static ClientLevel sourceLevel;
    private static Object sourceCameraEntity,sourcePipeline;
    private static RenderedEnvironmentState.Frame worldFrame;
    private static Frame captured;
    private static Map<String,UniformBlockWriter.Value> sourceSceneValues=Map.of();
    private static Optional<LegacyCelestialInputs.EndContext> sourceEnd=Optional.empty();
    private static String unavailable="Actual selected pack settings have not been installed";
    private GameRenderedEnvironment(){}

    /** Detached actual samples. Native radians are deliberately not converted back into degrees. */
    public record Raw(long renderFrameId,long sessionId,String dimension,long gameTime,long defaultClockTime,
                      boolean fixedTimeDimension,float worldPartialTick,double cameraX,double cameraY,double cameraZ,
                      float rainLevel,float rainStrength,float sunDegrees,float moonDegrees,float sunPathRotation) {
        public Raw {
            if(renderFrameId<=0||sessionId<=0)throw new IllegalArgumentException("Actual rendered/session identity is required");
            checkedDimension(dimension);
            for(float value:new float[]{worldPartialTick,rainLevel,rainStrength,sunDegrees,moonDegrees,sunPathRotation})
                if(!Float.isFinite(value))throw new IllegalArgumentException("Nonfinite actual environment sample");
            if(!Double.isFinite(cameraX)||!Double.isFinite(cameraY)||!Double.isFinite(cameraZ))
                throw new IllegalArgumentException("Nonfinite actual camera position");
            if(rainStrength!=clampedRain(rainLevel))throw new IllegalArgumentException("Rain strength is not its actual clamped sample");
        }
    }
    public static final class Frame {
        private final MinecraftFrameInputs.Snapshot snapshot;
        private final Raw raw;
        private final RenderedEnvironmentState.Frame environment;
        private final Optional<LegacyCelestialInputs.EndContext> endContext;
        private final Map<String,UniformBlockWriter.Value> values;
        private final Map<String,UniformBlockWriter.Value> sceneValues;
        private Frame(MinecraftFrameInputs.Snapshot snapshot,Raw raw,RenderedEnvironmentState.Frame environment,
                      Map<String,UniformBlockWriter.Value> values,Map<String,UniformBlockWriter.Value> sceneValues){
            this.snapshot=snapshot;this.raw=raw;this.environment=environment;this.values=Map.copyOf(values);this.endContext=sourceEnd;
            this.sceneValues=Map.copyOf(sceneValues);
        }
        public Raw raw(){return raw;}
        public RenderedEnvironmentState.Frame environment(){return environment;}
        public Optional<LegacyCelestialInputs.EndContext> endContext(){return endContext;}
        public Map<String,UniformBlockWriter.Value> valuesFor(MinecraftFrameInputs.Snapshot current){
            RenderSystem.assertOnRenderThread();GameInputDispatch.requireActive(current);
            if(snapshot!=current||captured!=this||GameRenderedEnvironment.raw!=raw||renderFrameId!=raw.renderFrameId()
                    ||selected==null||selected.sessionId()!=raw.sessionId())
                throw new IllegalArgumentException("Rendered environment belongs to another live frame/session");
            return values;
        }
        public Map<String,UniformBlockWriter.Value> sceneValuesFor(MinecraftFrameInputs.Snapshot current){
            if(sceneValues.isEmpty())throw new IllegalStateException("Additional selected scene environment inputs are unavailable");
            var result=new TreeMap<>(sceneValues);
            result.put(GameAtlasInputs.UNIFORM,atlasFor(current).value());
            return Map.copyOf(result);
        }
        GameAtlasInputs.Binding atlasFor(MinecraftFrameInputs.Snapshot current){
            valuesFor(current);
            return GameAtlasInputs.capture(environment.pipelineToken());
        }
    }

    /** Only call after validating actual selected source/options/directives; there are no defaults. */
    public static void install(Settings actualSettings,float actualSunPathRotation,boolean actualEndFlashShadows){
        install(actualSettings,actualSunPathRotation,actualEndFlashShadows,LifecycleOwner.INPUT_CONTEXTS);
    }
    public static void install(Settings actualSettings,float actualSunPathRotation,boolean actualEndFlashShadows,LifecycleOwner lifecycle){
        var paths=new TreeMap<String,Float>();
        for(String dimension:DIMENSIONS)paths.put(dimension,actualSunPathRotation);
        install(actualSettings,paths,actualEndFlashShadows,lifecycle);
    }
    public static void install(Settings actualSettings,Map<String,Float> actualSunPaths,boolean actualEndFlashShadows,LifecycleOwner lifecycle){
        RenderSystem.assertOnRenderThread();Objects.requireNonNull(actualSettings,"actualSettings");Objects.requireNonNull(lifecycle,"lifecycle");
        var paths=Map.copyOf(actualSunPaths);
        if(!paths.keySet().equals(DIMENSIONS)||paths.values().stream().anyMatch(path->!Float.isFinite(path)))
            throw new IllegalArgumentException("Actual selected sunPathRotation is required for every supported dimension");
        long next=Math.incrementExact(sessionId);
        destroyContexts();sessionId=next;selected=new Selection(actualSettings,paths,actualEndFlashShadows,lifecycle,next);
        unavailable="Selected input session is installed; no matching actual world render has been sampled";
    }

    /** A reload destroys input contexts; the next actual creation resets the global timer. */
    public static void destroyContexts(){
        RenderSystem.assertOnRenderThread();contexts.clear();sceneStates.clear();if(state!=null)state.destroyPipelines();
        GameAtlasInputs.reset();
        clearFrame("Input contexts were destroyed; a matching creation/world sample is required");
    }
    public static void uninstall(){
        RenderSystem.assertOnRenderThread();destroyContexts();selected=null;
        unavailable="Actual selected pack settings have not been installed";
    }

    /** Steady-frame cache lookup; only the selected input-only mode synthesizes a new input token. */
    public static Object prepareDimension(String dimension){
        RenderSystem.assertOnRenderThread();checkedDimension(dimension);
        Selection selection=requireSelection();Object token=contexts.get(dimension);
        if(token==null){
            if(selection.lifecycle()!=LifecycleOwner.INPUT_CONTEXTS)
                throw new IllegalStateException("Actual pipeline owner has not registered this dimension");
            token=new Object();state().pipelineCreated(token,selection.settings());contexts.put(dimension,token);
        }
        if(GameSceneEnvironmentInputs.requested()||selection.lifecycle()==LifecycleOwner.EXTERNAL_PIPELINES)
            GameAtlasInputs.activate(token);
        return token;
    }

    /** Step2 handoff: actual pipeline creation supplies its real Java owner token, exactly once. */
    public static void pipelineCreated(String dimension,Object actualPipelineToken){
        RenderSystem.assertOnRenderThread();checkedDimension(dimension);Objects.requireNonNull(actualPipelineToken,"actualPipelineToken");
        Selection selection=requireSelection();
        if(selection.lifecycle()!=LifecycleOwner.EXTERNAL_PIPELINES||contexts.containsKey(dimension)
                ||contexts.values().stream().anyMatch(token->token==actualPipelineToken))
            throw new IllegalStateException("Actual pipeline lifecycle is not uniquely owned");
        state().pipelineCreated(actualPipelineToken,selection.settings());contexts.put(dimension,actualPipelineToken);
        clearFrame("Actual pipeline creation reset the clock; a world sample is required");
    }
    /** Hook: actual GameRenderer.render HEAD, including menu/paused renders. */
    public static void beginRenderFrame(GameRenderer renderer){
        if(!MinecraftFrameInputs.captureEnabled())return;
        try{
            RenderSystem.assertOnRenderThread();requireRenderer(renderer);
            clearFrame(selected==null?"Actual selected pack settings have not been installed":"No actual world environment sampled this render");
            long next=Math.incrementExact(renderFrameId);
            var pinned=TestTools.pinned();
            var pin=pinned==null||pinned.frame()<0?null:new dev.unifiedrenderer.integration.inputs.RenderedEnvironmentState.ClockPin(
                    pinned.frame(),pinned.frameTime(),pinned.frameTimeCounter());
            state().beginRenderFrame(next,net.minecraft.util.Util.getNanos(),pin);renderFrameId=next;
            GameAtlasInputs.beginFrame(next);
        }catch(RuntimeException|LinkageError|AssertionError failure){withhold(failure);}
    }

    /**
     * Hook: actual updateLevelInEngines(ClientLevel,boolean) HEAD. The inspected selected Euphoria
     * dimension map covers vanilla IDs; Iris recreates its pipeline when the new level has another
     * dimension than the last one. Leaving to the title or rejoining does not reset the clock/smoothers.
     * Actual pipeline ownership disables this input-only lifecycle approximation entirely.
     */
    public static void beforeLevelEngineUpdate(ClientLevel actualIncomingLevel){
        if(!MinecraftFrameInputs.captureEnabled())return;
        try{
            RenderSystem.assertOnRenderThread();clearFrame("World engines are changing; no matching rendered input is available");
            if(selected==null||selected.lifecycle()!=LifecycleOwner.INPUT_CONTEXTS||actualIncomingLevel==null)return;
            String dimension=DimensionSupport.id(actualIncomingLevel);
            if(!contexts.containsKey(dimension))destroyContexts();
            prepareDimension(dimension);
        }catch(RuntimeException|LinkageError|AssertionError failure){withhold(failure);}
    }

    /** Hook: once at actual GameRenderer.renderLevel HEAD, before draw-scoped consumers. */
    public static void beginWorldRender(GameRenderer renderer){
        if(!MinecraftFrameInputs.captureEnabled())return;
        try{
            RenderSystem.assertOnRenderThread();requireRenderer(renderer);clearFrame("Actual rendered world capture is incomplete");
            Selection selection=requireSelection();
            if(renderFrameId<=0||state==null||state.currentClock().isEmpty())
                throw new IllegalStateException("No unique actual GameRenderer.render start");
            var minecraft=Minecraft.getInstance();ClientLevel level=Objects.requireNonNull(minecraft.level,"actual rendered level");
            var game=renderer.gameRenderState();var world=game.levelRenderState;var camera=world.cameraRenderState;
            if(!WorldState.drawn(game)||!camera.initialized||!renderer.mainCamera().isInitialized()
                    ||minecraft.getCameraEntity()==null||renderer.mainCamera().entity()!=minecraft.getCameraEntity())
                throw new IllegalStateException("Actual rendered camera/world is unavailable or mismatched");
            float partial=WorldState.partial(world);
            if(Float.floatToIntBits(partial)!=Float.floatToIntBits(minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false)))
                throw new IllegalStateException("Rendered-world interpolation differs from inspected Iris partial tick");
            String dimension=DimensionSupport.id(level);
            float rain=level.getRainLevel(partial);var probe=renderer.mainCamera().attributeProbe();
            float sun=probe.getValue(EnvironmentAttributes.SUN_ANGLE,partial),moon=probe.getValue(EnvironmentAttributes.MOON_ANGLE,partial);
            Raw sample=new Raw(renderFrameId,selection.sessionId(),dimension,world.gameTime,level.getDefaultClockTime(),
                    level.dimensionType().hasFixedTime(),partial,camera.pos.x,camera.pos.y,camera.pos.z,
                    rain,clampedRain(rain),sun,moon,selection.sunPaths().get(dimension));
            WorldSample worldSample=sampleWorld(sample.gameTime(),sample.defaultClockTime(),sample.fixedTimeDimension(),sample.dimension(),sample.rainLevel());
            Object token=prepareDimension(dimension);
            RenderedEnvironmentState.Frame advanced=state.renderWorld(renderFrameId,token,worldSample);
            if(GameSceneEnvironmentInputs.requested()){
                var config=SceneInputSession.current().orElseThrow(()->new IllegalStateException("Additional scene inputs require the selected source configuration"));
                var inputs=GameSceneEnvironmentInputs.sample(minecraft,level,renderer.mainCamera(),partial,config.featureIds(),config.oldHandLight());
                inputs.putAll(advanced.values());
                inputs.put("worldTime",UniformBlockWriter.ints(worldSample.worldTime()));inputs.put("worldDay",UniformBlockWriter.ints(worldSample.worldDay()));
                sourceSceneValues=sceneStates.computeIfAbsent(token,ignored->new SceneEnvironmentState(config.uniformRules(),config.eyeBrightnessHalfLife()))
                        .update(advanced.clock(),inputs,camera.pos.x,camera.pos.y,camera.pos.z);
            }
            if(dimension.equals("minecraft:the_end")){
                var flash=level.endFlashState();sourceEnd=Optional.of(new LegacyCelestialInputs.EndContext(selection.endFlashShadows(),
                        flash==null?Optional.empty():Optional.of(new LegacyCelestialInputs.EndFlash(flash.getXAngle(),flash.getYAngle()))));
            }
            sourceLevel=level;sourceCameraEntity=minecraft.getCameraEntity();sourcePipeline=token;
            worldFrame=advanced;raw=sample;unavailable=null;
        }catch(RuntimeException|LinkageError|AssertionError failure){withhold(failure);}
    }

    /** Resolve only inside the existing active pre-HUD dispatch; stale snapshot/session use rejects. */
    public static Frame captureFor(MinecraftFrameInputs.Snapshot snapshot){
        RenderSystem.assertOnRenderThread();GameInputDispatch.requireActive(snapshot);requireSelection();
        if(raw==null||worldFrame==null||raw.renderFrameId()!=renderFrameId||raw.sessionId()!=selected.sessionId())
            throw new IllegalStateException("Rendered environment unavailable: "+unavailable);
        var minecraft=Minecraft.getInstance();
        if(minecraft.level!=sourceLevel||minecraft.getCameraEntity()!=sourceCameraEntity
                ||minecraft.gameRenderer.mainCamera().entity()!=sourceCameraEntity)
            throw new IllegalStateException("Environment world/camera owner changed after its actual render begin");
        requireMatches(raw,snapshot);
        if(captured!=null&&captured.snapshot==snapshot)return captured;
        var values=new TreeMap<String,UniformBlockWriter.Value>(state.valuesFor(renderFrameId,sourcePipeline));
        values.remove("rainStrength");
        var celestial=LegacyCelestialInputs.capture(snapshot,new LegacyCelestialInputs.Degrees(raw.sunDegrees(),raw.moonDegrees(),raw.sunPathRotation()),MinecraftFrameInputs.viewRotationProperties(snapshot),sourceEnd);
        values.putAll(celestial.valuesFor(snapshot));
        var sceneValues=new TreeMap<>(sourceSceneValues);
        if(GameSceneEnvironmentInputs.requested()){
            sceneValues.putAll(GameEnvironmentInputs.capture(snapshot).valuesFor(snapshot));
        }
        captured=new Frame(snapshot,raw,worldFrame,values,sceneValues);return captured;
    }
    public static Optional<Raw> currentRaw(){RenderSystem.assertOnRenderThread();return Optional.ofNullable(raw);}
    public static String unavailableReason(){return unavailable;}

    /** Pure helper preserves the existing verified GameUniformBridge world-time/range boundary. */
    static WorldSample sampleWorld(long gameTime,long defaultClockTime,boolean fixedTime,String dimension,float actualRain){
        checkedDimension(dimension);long day=defaultClockTime/24000L;
        if(day<Integer.MIN_VALUE||day>Integer.MAX_VALUE)throw new IllegalArgumentException("Actual worldDay is outside the signed uniform range");
        int time=!dimension.equals("minecraft:the_nether")&&!dimension.equals("minecraft:the_end")&&fixedTime?0:(int)(defaultClockTime%24000L);
        return new WorldSample(gameTime,time,(int)day,clampedRain(actualRain));
    }
    static float clampedRain(float actualRain){
        if(!Float.isFinite(actualRain))throw new IllegalArgumentException("Actual rain sample is unavailable");
        return Math.max(0f,Math.min(1f,actualRain));
    }
    static void requireMatches(Raw raw,MinecraftFrameInputs.Snapshot snapshot){
        Objects.requireNonNull(raw);Objects.requireNonNull(snapshot);
        if(!raw.dimension().equals(snapshot.dimension())||raw.gameTime()!=snapshot.gameTime()
                ||raw.defaultClockTime()!=snapshot.defaultClockTime()||raw.fixedTimeDimension()!=snapshot.fixedTimeDimension()
                ||Float.floatToIntBits(raw.worldPartialTick())!=Float.floatToIntBits(snapshot.worldPartialTick())
                ||raw.cameraX()!=snapshot.cameraX()||raw.cameraY()!=snapshot.cameraY()||raw.cameraZ()!=snapshot.cameraZ()
                ||Float.floatToIntBits(raw.rainLevel())!=Float.floatToIntBits(snapshot.rainLevel()))
            throw new IllegalArgumentException("Rendered environment raw data differs from this actual native frame");
    }
    private static String checkedDimension(String dimension){
        if(!DIMENSIONS.contains(Objects.requireNonNull(dimension,"dimension")))
            throw new IllegalArgumentException("Selected custom dimension mapping has not been verified: "+dimension);
        return dimension;
    }
    private static Selection requireSelection(){
        if(selected==null)throw new IllegalStateException("Actual selected pack settings have not been installed");return selected;
    }
    private static RenderedEnvironmentState state(){if(state==null)state=new RenderedEnvironmentState();return state;}
    private static void requireRenderer(GameRenderer renderer){
        if(renderer!=Minecraft.getInstance().gameRenderer)throw new IllegalArgumentException("Foreign actual GameRenderer");
    }
    private static void clearFrame(String reason){raw=null;sourceLevel=null;sourceCameraEntity=null;sourcePipeline=null;worldFrame=null;captured=null;sourceEnd=Optional.empty();sourceSceneValues=Map.of();unavailable=reason;}
    private static void withhold(Throwable failure){
        clearFrame(failure.getClass().getSimpleName()+": "+failure.getMessage());
        if(state!=null&&state.currentClock().isPresent()&&state.currentClock().orElseThrow().sequence()==renderFrameId)
            state.worldUnavailable(renderFrameId,unavailable);
    }
}
