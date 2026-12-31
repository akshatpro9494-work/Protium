package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.inputs.LegacyShadowInputs;
import dev.unifiedrenderer.integration.inputs.LegacyShadowCulling;
import dev.unifiedrenderer.integration.inputs.LegacyCelestialInputs;
import dev.unifiedrenderer.integration.inputs.LegacyCameraInputs;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.integration.scene.SelectedSceneInputConfig;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Vector3d;

import java.util.Map;

/** Binds selected shadow policy and an explicit reference depth basis to the live world-input phase. */
public final class GameShadowInputs {
    private static final String REFERENCE_DEPTH_PROPERTY = "unifiedrenderer.referenceShadowZeroToOne";

    private GameShadowInputs() { }

    public static final class Frame {
        private final GameRenderedEnvironment.Frame environment;
        private final SelectedSceneInputConfig.Config selection;
        private final LegacyShadowInputs.Policy policy;
        private final Map<String, UniformBlockWriter.Value> values;

        private Frame(GameRenderedEnvironment.Frame environment, SelectedSceneInputConfig.Config selection,
                      LegacyShadowInputs.Policy policy, Map<String, UniformBlockWriter.Value> values) {
            this.environment = environment;
            this.selection = selection;
            this.policy = policy;
            this.values = values;
        }

        public LegacyShadowInputs.Policy policy() { return policy; }

        public Map<String, UniformBlockWriter.Value> valuesFor(MinecraftFrameInputs.Snapshot frame) {
            environment.valuesFor(frame);
            if (SceneInputSession.current().orElse(null) != selection)
                throw new IllegalArgumentException("Shadow inputs belong to a different selected scene session");
            return values;
        }
    }

    public static Frame captureFor(MinecraftFrameInputs.Snapshot frame, boolean actualReferenceZeroToOne) {
        var environment = GameRenderedEnvironment.captureFor(frame);
        var selection = SceneInputSession.current().orElseThrow(() -> new IllegalStateException("Actual selected shadow policy is unavailable"));
        var policy = selection.shadowPolicies().get(frame.dimension());
        if (policy == null) throw new IllegalStateException("No selected shadow policy for " + frame.dimension());
        var angle = (UniformBlockWriter.FloatValue) environment.valuesFor(frame).get("shadowAngle");
        var values = LegacyShadowInputs.evaluate(policy, frame.cameraX(), frame.cameraY(), frame.cameraZ(),
                angle.components()[0], environment.raw().sunPathRotation(), environment.endContext(), actualReferenceZeroToOne);
        return new Frame(environment, selection, policy, values);
    }

    /** Supplies the selected caster volume from the same camera and environment as the rendered frame. */
    public static LegacyShadowCulling cullingFor(MinecraftFrameInputs.Snapshot frame) {
        var environment = GameRenderedEnvironment.captureFor(frame);
        var selection = SceneInputSession.current().orElseThrow(() -> new IllegalStateException("Actual selected shadow policy is unavailable"));
        var raw = environment.raw();
        var light = LegacyCelestialInputs.shadowWorldDirection(
                new LegacyCelestialInputs.Degrees(raw.sunDegrees(), raw.moonDegrees(), raw.sunPathRotation()), environment.endContext());
        var cameraClip = new Matrix4f().set(LegacyCameraInputs.undoReversedZ(frame.projection(), frame.zeroToOneDepth()))
                .mul(new Matrix4f().set(frame.viewRotation()).assume(MinecraftFrameInputs.viewRotationProperties(frame)));
        return new LegacyShadowCulling(selection.shadowCulling(), selection.shadowPolicies().get(frame.dimension()),
                selection.shadowVoxelDistances().getOrDefault(frame.dimension(), 0f), Minecraft.getInstance().options.getEffectiveRenderDistance() * 16,
                new Vector3d(frame.cameraX(), frame.cameraY(), frame.cameraZ()), cameraClip, light);
    }

}
