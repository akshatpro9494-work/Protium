package dev.unifiedrenderer.integration.inputs;

import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.inputs.LegacyEnvironmentInputs.ClockFrame;
import dev.unifiedrenderer.integration.inputs.LegacyEnvironmentInputs.CustomSmoother;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static dev.unifiedrenderer.compiler.UniformBlockWriter.floats;
import static dev.unifiedrenderer.compiler.UniformBlockWriter.ints;

/** The values of one pipeline that depend on its earlier frames: the smoothed eye light, the camera path and the pack's own uniforms. */
public final class SceneEnvironmentState {
    /**
     * Every value the pack's rules may read, by the name and type Iris 1.11.7 gives it. The game supplies all of them each
     * frame, except the camera positions and the smoothed eye light, which come from this state.
     */
    public static final Map<String, String> INPUTS = Map.ofEntries(
            Map.entry("aspectRatio", "float"), Map.entry("biome", "int"), Map.entry("biome_category", "int"),
            Map.entry("biome_precipitation", "int"), Map.entry("blindness", "float"), Map.entry("cameraPosition", "vec3"),
            Map.entry("cameraPositionInt", "ivec3"), Map.entry("cloudHeight", "float"), Map.entry("currentPlayerArmor", "float"),
            Map.entry("darknessFactor", "float"), Map.entry("endFlashIntensity", "float"), Map.entry("eyeAltitude", "float"),
            Map.entry("eyeBrightness", "ivec2"), Map.entry("eyeBrightnessSmooth", "ivec2"), Map.entry("firstPersonCamera", "bool"),
            Map.entry("euphoriaPatchesCloudAlpha", "float"), Map.entry("euphoriaPatchesCurrentDayMillis", "int"),
            Map.entry("euphoriaPatchesFrozenTimeOffset", "float"), Map.entry("euphoriaPatchesIsCurrentBiomeModded", "bool"),
            Map.entry("euphoriaPatchesIsDayAdvancing", "bool"), Map.entry("euphoriaPatchesMaceWavePos0", "ivec3"),
            Map.entry("euphoriaPatchesMaceWavePos1", "ivec3"), Map.entry("euphoriaPatchesMaceWaveState", "vec4"),
            Map.entry("frameCounter", "int"), Map.entry("frameTime", "float"), Map.entry("frameTimeCounter", "float"),
            Map.entry("heavyFog", "bool"), Map.entry("heldBlockLightValue", "int"), Map.entry("heldBlockLightValue2", "int"),
            Map.entry("heldItemId", "int"), Map.entry("heldItemId2", "int"), Map.entry("hideGUI", "bool"),
            Map.entry("isEyeInWater", "int"), Map.entry("isRightHanded", "bool"), Map.entry("isSpectator", "bool"),
            Map.entry("is_burning", "bool"), Map.entry("is_hurt", "bool"), Map.entry("is_invisible", "bool"),
            Map.entry("is_on_ground", "bool"), Map.entry("is_sneaking", "bool"), Map.entry("is_sprinting", "bool"),
            Map.entry("moonPhase", "int"), Map.entry("playerLookVector", "vec3"), Map.entry("previousCameraPosition", "vec3"),
            Map.entry("rainStrength", "float"), Map.entry("relativeEyePosition", "vec3"),
            Map.entry("skyColor", "vec3"), Map.entry("temperature", "float"), Map.entry("thunderStrength", "float"),
            Map.entry("viewHeight", "float"), Map.entry("viewWidth", "float"), Map.entry("wetness", "float"),
            Map.entry("worldDay", "int"), Map.entry("worldTime", "int"));

    private final float eyeBrightnessHalfLife;
    private final PackUniformRules.State rules;
    private final CustomSmoother blockLight = new CustomSmoother();
    private final CustomSmoother skyLight = new CustomSmoother();
    private double lastX, lastY, lastZ, shiftX, shiftZ;

    public SceneEnvironmentState(PackUniformRules rules, float eyeBrightnessHalfLife) {
        this.rules = rules.newState();
        this.eyeBrightnessHalfLife = eyeBrightnessHalfLife;
    }

    /** The game's values of this frame together with everything that follows from them. Call once per rendered world frame. */
    public Map<String, UniformBlockWriter.Value> update(ClockFrame frame, Map<String, UniformBlockWriter.Value> game,
                                                       double cameraX, double cameraY, double cameraZ) {
        var light = ((UniformBlockWriter.IntValue) Objects.requireNonNull(game.get("eyeBrightness"), "eyeBrightness")).components();
        var values = new HashMap<>(game);
        values.putAll(frame.values());
        values.put("eyeBrightnessSmooth", ints((int) blockLight.update(frame, light[0], eyeBrightnessHalfLife, eyeBrightnessHalfLife),
                (int) skyLight.update(frame, light[1], eyeBrightnessHalfLife, eyeBrightnessHalfLife)));
        // The shaders take the camera from the frame itself; only the rules read this path, whose first step starts at zero.
        var read = new HashMap<>(values);
        moveCamera(read, cameraX, cameraY, cameraZ);
        values.putAll(rules.update(frame, read));
        return values;
    }

    /** Both positions are moved back towards the origin together, so that their difference survives the conversion to floats. */
    private void moveCamera(Map<String, UniformBlockWriter.Value> read, double x, double y, double z) {
        double currentX = x + shiftX, currentZ = z + shiftZ;
        double moveX = LegacyCameraInputs.originAdjustment(currentX, lastX), moveZ = LegacyCameraInputs.originAdjustment(currentZ, lastZ);
        currentX += moveX;
        currentZ += moveZ;
        read.put("cameraPosition", floats((float) currentX, (float) y, (float) currentZ));
        read.put("previousCameraPosition", floats((float) (lastX + moveX), (float) lastY, (float) (lastZ + moveZ)));
        shiftX += moveX;
        shiftZ += moveZ;
        lastX = currentX;
        lastY = y;
        lastZ = currentZ;
    }
}
