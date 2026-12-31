package dev.unifiedrenderer.integration.inputs;

import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.inputs.LegacyEnvironmentInputs.ClockFrame;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The clock, rain and wetness of the rendered world, per pipeline, on the lifecycle of Iris.
 * The caller supplies actual GameRenderer.render starts and actual pipeline creation/destruction.
 * World epochs, camera changes, viewport changes and paused ticks are not reset permissions.
 * Values are detached provider snapshots; this is not a per-program uniform upload cache.
 */
public final class RenderedEnvironmentState {
    /** Values must come from the selected pack directives/options, with no fallback configuration. */
    public record Settings(float wetnessHalfLife,float drynessHalfLife) {
        public Settings {
            halfLife(wetnessHalfLife,"wetnessHalfLife");
            halfLife(drynessHalfLife,"drynessHalfLife");
        }
    }

    /** World time/day use Iris meanings, not native total gameTime or an interpolated tick substitute. */
    public record WorldSample(long gameTime,int worldTime,int worldDay,float rainStrength) {
        public WorldSample {
            if(worldTime<=-24000||worldTime>=24000)
                throw new IllegalArgumentException("worldTime must be the actual Iris day remainder/fixed-time value");
            if(!Float.isFinite(rainStrength)||rainStrength<0||rainStrength>1)
                throw new IllegalArgumentException("rainStrength must be the actual clamped rendered-world sample");
        }
    }

    /** A detached snapshot. Use valuesFor on the state when live frame identity must be proved. */
    public static final class Frame {
        private final long renderFrameId;
        private final Object pipelineToken;
        private final ClockFrame clock;
        private final Settings settings;
        private final WorldSample sample;
        private final Map<String,UniformBlockWriter.Value> values;
        private Frame(long renderFrameId,Object pipelineToken,ClockFrame clock,Settings settings,
                      WorldSample sample,Map<String,UniformBlockWriter.Value> values) {
            this.renderFrameId=renderFrameId;this.pipelineToken=pipelineToken;this.clock=clock;
            this.settings=settings;this.sample=sample;this.values=Map.copyOf(values);
        }
        public long renderFrameId(){return renderFrameId;}
        public Object pipelineToken(){return pipelineToken;}
        public ClockFrame clock(){return clock;}
        public Settings settings(){return settings;}
        public WorldSample sample(){return sample;}
        public Map<String,UniformBlockWriter.Value> values(){return values;}
    }

    private static final Map<String,String> TYPES=Map.of(
            "frameCounter","int","frameTime","float","frameTimeCounter","float","framemod2","float",
            "rainStrength","float","wetness","float");
    private final Thread owner=Thread.currentThread();
    private final LegacyEnvironmentInputs.FrameClock clock=new LegacyEnvironmentInputs.FrameClock();
    private final IdentityHashMap<Object,PipelineState> pipelines=new IdentityHashMap<>();
    private long renderFrameId,worldRenderedFrameId;
    private ClockFrame currentClock;
    private Frame current;
    private String unavailable="No unique actual GameRenderer.render start has been observed";

    public static Map<String,String> supportedTypes(){return TYPES;}

    /** Exactly once at each actual GameRenderer.render HEAD, including its menu/paused renders. */
    public ClockFrame beginRenderFrame(long actualFrameId,long actualMonotonicStartNanos) {
        return beginRenderFrame(actualFrameId,actualMonotonicStartNanos,null);
    }

    /** Fixed pack clock for a deterministic comparison frame; the real timer still advances underneath. */
    public record ClockPin(int frameCounter,float frameTime,float frameTimeCounter) { }

    /** As {@link #beginRenderFrame(long,long)}, publishing {@code pin} instead of the timer when it is non-null. */
    public ClockFrame beginRenderFrame(long actualFrameId,long actualMonotonicStartNanos,ClockPin pin) {
        checkThread();
        if(actualFrameId<=0||actualFrameId<=renderFrameId)
            throw new IllegalArgumentException("A unique later actual render frame is required");
        ClockFrame advanced=clock.beginFrame(actualMonotonicStartNanos);
        // Pipeline creation resets Iris's bounded clock; actual render identity remains monotonic.
        currentClock=pin!=null?new ClockFrame(actualFrameId,pin.frameCounter(),pin.frameTime(),pin.frameTimeCounter())
                :new ClockFrame(actualFrameId,advanced.frameCounter(),advanced.frameTime(),advanced.frameTimeCounter());
        renderFrameId=actualFrameId;current=null;
        unavailable="No matching rendered-world environment has been sampled in this frame";
        return currentClock;
    }

    /**
     * Call at actual new-pipeline creation, including creation during a rendered frame. Iris resets
     * both global clocks before construction; existing cached pipeline smoothers are not reset.
     */
    public void pipelineCreated(Object pipelineToken,Settings selectedSettings) {
        checkThread();Objects.requireNonNull(pipelineToken,"pipelineToken");
        Objects.requireNonNull(selectedSettings,"selectedSettings");
        if(pipelines.containsKey(pipelineToken))throw new IllegalArgumentException("Pipeline token is already live");
        PipelineState state=new PipelineState(selectedSettings);
        pipelines.put(pipelineToken,state);clock.reset();
        // A mid-frame reset is an observed reset value, not an invented additional beginFrame.
        currentClock=renderFrameId==0?null:new ClockFrame(renderFrameId,0,0,0);
        current=null;unavailable="Pipeline creation reset the clock; a matching world sample is required";
    }

    /** Pipeline destruction does not itself reset Iris's global clock. */
    public void pipelineDestroyed(Object pipelineToken) {
        checkThread();Objects.requireNonNull(pipelineToken,"pipelineToken");
        if(pipelines.remove(pipelineToken)==null)throw new IllegalArgumentException("Pipeline token is not live");
        if(current!=null&&current.pipelineToken()==pipelineToken){
            current=null;unavailable="The sampled environment pipeline was destroyed";
        }
    }

    /** Actual reload/destruction clears pipeline-owned smoothers; the next creation resets clocks. */
    public void destroyPipelines() {
        checkThread();pipelines.clear();current=null;
        unavailable="No live environment pipeline remains";
    }

    /**
     * Once per actual world render, after actual rain/time capture. The frame notifier updates
     * wetness here; the pack's own rules follow in {@link SceneEnvironmentState}. Missing world/camera data must use worldUnavailable.
     * Pause has no special smoothing branch: a rendered paused world still notifies once.
     */
    public Frame renderWorld(long actualFrameId,Object pipelineToken,WorldSample actualSample) {
        checkThread();requireFrame(actualFrameId);Objects.requireNonNull(pipelineToken,"pipelineToken");
        Objects.requireNonNull(actualSample,"actualSample");
        PipelineState state=pipelines.get(pipelineToken);
        if(state==null)throw new IllegalArgumentException("No actual live configured pipeline for this environment sample");
        if(worldRenderedFrameId==actualFrameId)throw new IllegalArgumentException("Rendered-world environment already advanced this actual frame");
        float wetness=state.wetness.update(currentClock,actualSample.rainStrength());
        var values=new TreeMap<String,UniformBlockWriter.Value>(currentClock.values());
        values.put("rainStrength",UniformBlockWriter.floats(actualSample.rainStrength()));
        values.put("wetness",UniformBlockWriter.floats(wetness));
        Frame candidate=new Frame(actualFrameId,pipelineToken,currentClock,state.settings,actualSample,values);
        worldRenderedFrameId=actualFrameId;current=candidate;unavailable=null;
        return candidate;
    }

    /** Withholding is not a timer, wetness or expression reset and supplies no placeholder values. */
    public void worldUnavailable(long actualFrameId,String reason) {
        checkThread();requireFrame(actualFrameId);
        if(reason==null||reason.isBlank())throw new IllegalArgumentException("An explicit unavailable reason is required");
        current=null;unavailable=reason;
    }

    public Optional<ClockFrame> currentClock(){checkThread();return Optional.ofNullable(currentClock);}
    public Optional<Frame> current(){checkThread();return Optional.ofNullable(current);}
    public String unavailableReason(){checkThread();return unavailable;}
    public Map<String,UniformBlockWriter.Value> valuesFor(long actualFrameId,Object pipelineToken) {
        checkThread();requireFrame(actualFrameId);
        if(current==null||current.pipelineToken()!=pipelineToken)
            throw new IllegalStateException("No matching live rendered-world environment: "+unavailable);
        return current.values();
    }

    private void requireFrame(long actualFrameId) {
        if(renderFrameId==0||currentClock==null||actualFrameId!=renderFrameId)
            throw new IllegalArgumentException("Environment operation requires this unique actual rendered frame");
    }
    private void checkThread(){
        if(Thread.currentThread()!=owner)throw new IllegalStateException("Rendered environment state is thread confined");
    }
    private static void halfLife(float value,String name) {
        if(!Float.isFinite(value)||value<=0)
            throw new IllegalArgumentException(name+" is outside the verified smoothing domain");
        float scaled=value*.1f,rate=(float)(1d/((double)scaled/Math.log(2d)));
        if(!(scaled>0)||!Float.isFinite(rate)||!(rate>0))
            throw new IllegalArgumentException(name+" cannot be represented by the verified decay formula");
    }
    private static final class PipelineState {
        private final Settings settings;
        private final LegacyEnvironmentInputs.WetnessTracker wetness;
        private PipelineState(Settings settings){this.settings=settings;wetness=new LegacyEnvironmentInputs.WetnessTracker(settings.wetnessHalfLife(),settings.drynessHalfLife());}
    }
}
