package dev.unifiedrenderer.integration.inputs;

import dev.unifiedrenderer.compiler.UniformBlockWriter;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;

/** Verified CPU formulas only. Callers supply captured game values and own renderer/pack lifecycles. */
public final class LegacyEnvironmentInputs {
    public static final int FRAME_COUNTER_PERIOD = 720_720;
    private static final double LOG_TWO = Math.log(2.0);
    private LegacyEnvironmentInputs() { }

    /** Actual FogData.color RGB, without gamma, tonemapping, blending or fabricated sky fallback. */
    public record FogColor(double red, double green, double blue) {
        public FogColor { finiteFloat(red,"fog red"); finiteFloat(green,"fog green"); finiteFloat(blue,"fog blue"); }
        public UniformBlockWriter.FloatValue value() {
            return UniformBlockWriter.floats((float)red,(float)green,(float)blue);
        }
    }

    /**
     * Absence expresses an inapplicable game branch, never an unknown value. A living camera needs
     * its actual GameRenderer.nightVisionScale; a conduit-bearing player needs actual water vision.
     */
    public record NightVisionSample(boolean cameraIsLiving, OptionalDouble cameraNightVisionScale,
                                    boolean playerPresent, boolean playerHasConduitPower,
                                    OptionalDouble playerWaterVision) {
        public NightVisionSample {
            Objects.requireNonNull(cameraNightVisionScale,"cameraNightVisionScale");
            Objects.requireNonNull(playerWaterVision,"playerWaterVision");
            if (cameraIsLiving != cameraNightVisionScale.isPresent())
                throw new IllegalArgumentException("Living-camera branch requires its actual scale; nonliving branch must omit it");
            if (!playerPresent && playerHasConduitPower)
                throw new IllegalArgumentException("An absent player cannot have conduit power");
            if ((playerPresent && playerHasConduitPower) != playerWaterVision.isPresent())
                throw new IllegalArgumentException("Conduit branch requires actual water vision; inactive branch must omit it");
            cameraNightVisionScale.ifPresent(value -> finiteFloat(value,"camera night vision"));
            playerWaterVision.ifPresent(value -> finiteFloat(value,"player water vision"));
        }
    }
    public static float nightVision(NightVisionSample raw) {
        Objects.requireNonNull(raw,"raw");
        if (raw.cameraIsLiving()) {
            float scale=(float)raw.cameraNightVisionScale().orElseThrow();
            if (scale>0) return Math.min(1f,scale);
        }
        if (raw.playerPresent() && raw.playerHasConduitPower()) {
            float water=(float)raw.playerWaterVision().orElseThrow();
            if (water>0) return Math.min(1f,water);
        }
        return 0f;
    }
    /** Iris exposes the raw gamma option converted to float; it does not clamp or apply gamma here. */
    public static float screenBrightness(double actualGammaOption) {
        return finiteFloat(actualGammaOption,"actual gamma option");
    }
    public static Map<String,UniformBlockWriter.Value> stateless(FogColor actualFog,
            NightVisionSample actualNightVision,double actualGammaOption) {
        return Map.of("fogColor",Objects.requireNonNull(actualFog,"actualFog").value(),
                "nightVision",UniformBlockWriter.floats(nightVision(actualNightVision)),
                "screenBrightness",UniformBlockWriter.floats(screenBrightness(actualGammaOption)));
    }
    /** Pack expression over Iris's bounded counter, rather than parity of an unrelated frame index. */
    public static float framemod2(int irisFrameCounter) {
        if (irisFrameCounter<0 || irisFrameCounter>=FRAME_COUNTER_PERIOD)
            throw new IllegalArgumentException("Frame counter is outside the verified Iris period");
        return irisFrameCounter%2;
    }

    public record ClockFrame(long sequence,int frameCounter,float frameTime,float frameTimeCounter) {
        public ClockFrame {
            if (sequence<=0 || frameCounter<0 || frameCounter>=FRAME_COUNTER_PERIOD)
                throw new IllegalArgumentException("Invalid rendered clock frame");
            finite(frameTime,"frame time"); finite(frameTimeCounter,"frame time counter");
            if (frameTime<0 || frameTimeCounter<0 || frameTimeCounter>=3600)
                throw new IllegalArgumentException("Clock values outside verified nonnegative timer range");
        }
        public Map<String,UniformBlockWriter.Value> values() {
            return Map.of("frameCounter",UniformBlockWriter.ints(frameCounter),
                    "frameTime",UniformBlockWriter.floats(frameTime),
                    "frameTimeCounter",UniformBlockWriter.floats(frameTimeCounter),
                    "framemod2",UniformBlockWriter.floats(LegacyEnvironmentInputs.framemod2(frameCounter)));
        }
        /** Euphoria's floating-point TAA phase uses the bounded Iris frame counter. */
        public float framemod8() { return frameCounter % 8; }
    }

    /**
     * Explicit renderer/pack timer. One call per actual rendered begin-frame; reset is caller-owned.
     * It never consults wall time itself and never equates a world epoch with an Iris lifecycle.
     */
    public static final class FrameClock {
        private final Thread owner=Thread.currentThread();
        private long sequence,lastStart;
        private ClockFrame current;
        public Optional<ClockFrame> current() { checkThread(owner); return Optional.ofNullable(current); }
        public ClockFrame beginFrame(long actualMonotonicStartNanos) {
            checkThread(owner);
            long nextSequence=Math.incrementExact(sequence);
            long nanos=current==null?0:actualMonotonicStartNanos-lastStart;
            if (nanos<0) throw new IllegalArgumentException("Rendered frame clock moved backwards or exceeded supported interval");
            // Truncate EACH interval to whole milliseconds before converting/accumulating floats.
            float seconds=(float)((nanos/1000L)/1000L)/1000f;
            float total=(current==null?0f:current.frameTimeCounter())+seconds;
            if (total>=3600f) total=0f;
            int count=current==null?1:(current.frameCounter()+1)%FRAME_COUNTER_PERIOD;
            ClockFrame candidate=new ClockFrame(nextSequence,count,seconds,total);
            lastStart=actualMonotonicStartNanos; sequence=nextSequence; current=candidate;
            return candidate;
        }
        public void reset() { checkThread(owner); sequence=0; lastStart=0; current=null; }
    }

    /** Builtin wetness uses positive pack wetness/dryness half-lives, each scaled by 0.1. */
    public static final class WetnessTracker {
        private final Smoothing state=new Smoothing();
        private final float wetHalfLife,dryHalfLife;
        public WetnessTracker(float actualWetnessHalfLife,float actualDrynessHalfLife) {
            positive(actualWetnessHalfLife,"wetness half-life"); positive(actualDrynessHalfLife,"dryness half-life");
            wetHalfLife=actualWetnessHalfLife; dryHalfLife=actualDrynessHalfLife;
        }
        public float update(ClockFrame frame,float actualClampedRainStrength) {
            finite(actualClampedRainStrength,"rain strength");
            if (actualClampedRainStrength<0 || actualClampedRainStrength>1)
                throw new IllegalArgumentException("Wetness needs actual rain strength clamped to [0,1]");
            return state.update(frame,actualClampedRainStrength,wetHalfLife,dryHalfLife,false);
        }
        public OptionalDouble current() { return state.current(); }
        public void reset() { state.reset(); }
    }

    /**
     * One resolved smooth() expression's state. Caller supplies selected pack half-lives; zero means
     * immediate assignment in this expression variant. No implicit expression IDs or graph defaults.
     */
    public static final class CustomSmoother {
        private final Smoothing state=new Smoothing();
        public float update(ClockFrame frame,float actualExpressionValue,float actualUpHalfLife,float actualDownHalfLife) {
            return state.update(frame,actualExpressionValue,actualUpHalfLife,actualDownHalfLife,true);
        }
        public OptionalDouble current() { return state.current(); }
        public void reset() { state.reset(); }
    }

    private static final class Smoothing {
        private final Thread owner=Thread.currentThread();
        private boolean initialized;
        private long sequence;
        private float accumulator;
        OptionalDouble current() { checkThread(owner); return initialized?OptionalDouble.of(accumulator):OptionalDouble.empty(); }
        float update(ClockFrame frame,float target,float up,float down,boolean zeroIsImmediate) {
            checkThread(owner); Objects.requireNonNull(frame,"frame");
            finite(target,"smoothing target"); finite(up,"up half-life"); finite(down,"down half-life");
            if (up<0 || down<0 || (!zeroIsImmediate && (up==0 || down==0)))
                throw new IllegalArgumentException("Smoothing half-life outside supported domain");
            if (initialized && frame.sequence()<=sequence)
                throw new IllegalArgumentException("Smoothing requires a later rendered frame; reset explicitly for a new lifecycle");
            float upRate=decayRate(up), downRate=decayRate(down);
            float next=target;
            if (initialized) {
                float halfLife=target>accumulator?up:down;
                if (halfLife!=0) {
                    // Preserve the float-stage conversions of the inspected provider's decay formula.
                    float rate=target>accumulator?upRate:downRate;
                    float residual=(float)Math.exp((double)(-rate*frame.frameTime()));
                    float blend=1f-residual;
                    next=(1f-blend)*accumulator+blend*target;
                }
            }
            finite(next,"smoothed result");
            accumulator=next; sequence=frame.sequence(); initialized=true;
            return next;
        }
        void reset() { checkThread(owner); initialized=false; sequence=0; accumulator=0; }
    }
    private static float decayRate(float halfLife) {
        if (halfLife==0) return 0;
        float scaled=halfLife*0.1f;
        float rate=(float)(1d/((double)scaled/LOG_TWO));
        if (!(scaled>0) || !Float.isFinite(rate) || !(rate>0))
            throw new IllegalArgumentException("Scaled smoothing half-life/decay cannot be represented");
        return rate;
    }
    private static float finiteFloat(double value,String name) {
        if (!Double.isFinite(value) || !Float.isFinite((float)value))
            throw new IllegalArgumentException(name+" must be finite and representable as float");
        return (float)value;
    }
    private static void finite(float value,String name) {
        if (!Float.isFinite(value)) throw new IllegalArgumentException(name+" must be finite");
    }
    private static void positive(float value,String name) {
        finite(value,name); if (!(value>0)) throw new IllegalArgumentException(name+" must be positive");
    }
    private static void checkThread(Thread owner) {
        if (Thread.currentThread()!=owner) throw new IllegalStateException("Environment tracker is thread confined");
    }
}
