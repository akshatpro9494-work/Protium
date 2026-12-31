package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.inputs.LegacyCameraInputs;
import dev.unifiedrenderer.integration.inputs.LegacyShadowInputs;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.integration.scene.TerrainDrawUniforms;
import dev.unifiedrenderer.integration.scene.TerrainMeshInputs.Layer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.gamerules.GameRules;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pack uniform values of one rendered game frame. Holds only the per-tick lightning sample between frames. */
final class LiveFrameUniforms {
    private LegacyCameraInputs.Lightning lightning;

    /** The lightning sample used by the latest {@link #shadow} call. */
    LegacyCameraInputs.Lightning lightning() { return lightning; }

    private LegacyCameraInputs.Lightning sampleLightning(MinecraftFrameInputs.Snapshot frame) {
        if (lightning != null && lightning.current(frame.worldEpoch(), frame.gameTime())) return lightning;
        var client = Minecraft.getInstance();
        var level = java.util.Objects.requireNonNull(client.level);
        // Match Iris's per-tick entity query, independent of visibility or a submitted bolt mesh.
        for (var entity : level.entitiesForRendering()) {
            if (!(entity instanceof net.minecraft.world.entity.LightningBolt)) continue;
            var pos = entity.getPosition(client.getDeltaTracker().getGameTimeDeltaPartialTick(true));
            return new LegacyCameraInputs.Lightning(frame.worldEpoch(), frame.gameTime(),
                    frame.cameraX(), frame.cameraY(), frame.cameraZ(), pos.x, pos.y, pos.z, true);
        }
        return new LegacyCameraInputs.Lightning(frame.worldEpoch(), frame.gameTime(),
                frame.cameraX(), frame.cameraY(), frame.cameraZ(), 0, 0, 0, false);
    }

    /** Values for the shadow pass. {@code overrides} replaces supplied values by name, for isolated controls only. */
    Map<Layer, Map<String, UniformBlockWriter.Value>> shadow(MinecraftFrameInputs.Snapshot frame, LegacyCameraInputs.Frame camera,
            int atlasWidth, int atlasHeight, int shadowResolution, Map<String, Float> overrides) {
        var environment = GameRenderedEnvironment.captureFor(frame);
        // Iris builds on the reference device's zero-to-one basis, then converts the exposed
        // pack uniform to the symmetric clip interval before computing the inverse.
        var shadow = GameShadowInputs.captureFor(frame, true).valuesFor(frame);
        var values = new LinkedHashMap<>(camera.valuesFor(frame));
        values.putAll(environment.valuesFor(frame));
        values.putAll(environment.sceneValuesFor(frame));
        values.putAll(shadow);
        lightning = sampleLightning(frame);
        values.put("lightningBoltPosition", lightning.uniform());
        values.put("atlasSize", UniformBlockWriter.ints(atlasWidth, atlasHeight));
        for (var id : List.of("entityId", "blockEntityId", "currentRenderedItemId")) values.put(id, UniformBlockWriter.ints(0));
        var previous = frame.previous().orElseThrow();
        values.put("cameraPositionFract", LegacyCameraInputs.cameraFractions(frame.cameraX(), frame.cameraY(), frame.cameraZ()));
        values.put("previousCameraPositionInt", UniformBlockWriter.ints((int) Math.floor(previous.cameraX()), (int) Math.floor(previous.cameraY()), (int) Math.floor(previous.cameraZ())));
        values.put("previousCameraPositionFract", LegacyCameraInputs.cameraFractions(previous.cameraX(), previous.cameraY(), previous.cameraZ()));
        var modelView = matrix(shadow.get("shadowModelView"));
        var projection = LegacyShadowInputs.shaderProjection(matrix(shadow.get("shadowProjection")), true);
        values.put("shadowProjection", UniformBlockWriter.floats(projection.get(new float[16])));
        values.put("shadowProjectionInverse", UniformBlockWriter.floats(new Matrix4f(projection).invert().get(new float[16])));
        values.put("urTranslator_modelView", UniformBlockWriter.floats(modelView.get(new float[16])));
        values.put("urTranslator_modelViewProjection", UniformBlockWriter.floats(projection.mul(modelView).get(new float[16])));
        values.put("urTranslator_normalMatrix", UniformBlockWriter.floats(modelView.normal(new Matrix3f()).get(new float[9])));
        values.put("urTranslator_textureMatrix0", UniformBlockWriter.floats(new Matrix4f().get(new float[16])));
        values.put("urTranslator_textureMatrix1", UniformBlockWriter.floats(TerrainDrawUniforms.lightmapMatrix()));
        values.put("urTranslator_viewportHeight", UniformBlockWriter.floats(shadowResolution));
        var macros = SceneInputSession.current().orElseThrow().environmentMacros();
        var layers = new EnumMap<Layer, Map<String, UniformBlockWriter.Value>>(Layer.class);
        for (var layer : Layer.values()) {
            var copy = new LinkedHashMap<>(values);
            overrides.forEach((name, value) -> {
                require(copy.containsKey(name), "Missing live uniform for injection " + name);
                copy.put(name, UniformBlockWriter.floats(value));
            });
            copy.put("renderStage", UniformBlockWriter.ints(Integer.parseInt(macros.get("MC_RENDER_STAGE_TERRAIN_" + layer.name()))));
            float alphaReference = switch (layer) {
                case SOLID -> -1;
                case CUTOUT -> 0.5f;
                case TRANSLUCENT -> 0.1f;
            };
            copy.put(LegacyShaderTranslator.SHADOW_ALPHA_REFERENCE, UniformBlockWriter.floats(alphaReference));
            layers.put(layer, Map.copyOf(copy));
        }
        return layers;
    }

    /**
     * A program reads a uniform that has no live source. The value a pack declares for it is what the uniform has before
     * Iris sets it, so using that would be wrong without anyone noticing.
     */
    static IllegalStateException missing(String uniform, String program) {
        return new IllegalStateException("No live source for the uniform " + uniform + " of " + program);
    }

    /** Values for the main scene passes, layered over the shadow pass values of the same frame. */
    static Map<Layer, Map<String, UniformBlockWriter.Value>> scene(MinecraftFrameInputs.Snapshot frame,
            Map<Layer, Map<String, UniformBlockWriter.Value>> shadowValues) {
        var sceneUniforms = new EnumMap<Layer, Map<String, UniformBlockWriter.Value>>(Layer.class);
        var view = new Matrix4f().set(frame.viewRotation());
        // The standard GL projection; the gbuffers translator maps its clip depth to reverse-Z (Iris's convention).
        var projection = NativePackSky.gbuffersProjection(frame.projection(), frame.zeroToOneDepth()).get(new float[16]);
        for (var layer : Layer.values()) {
            var values = new LinkedHashMap<>(shadowValues.get(layer));
            values.put("urTranslator_modelView", UniformBlockWriter.floats(view.get(new float[16])));
            values.put("urTranslator_projection", UniformBlockWriter.floats(projection));
            values.put("urTranslator_modelViewProjection", UniformBlockWriter.floats(
                    new Matrix4f().set(projection).mul(view).get(new float[16])));
            values.put("urTranslator_normalMatrix", UniformBlockWriter.floats(view.normal(new Matrix3f()).get(new float[9])));
            values.put("urTranslator_viewportHeight", UniformBlockWriter.floats(frame.height()));
            values.put("viewWidth", UniformBlockWriter.floats(frame.width()));
            values.put("viewHeight", UniformBlockWriter.floats(frame.height()));
            // What the lightmap of this frame was darkened by, zero without the effect.
            values.put("darknessLightFactor", UniformBlockWriter.floats(frame.darknessScale()));
            if (layer == Layer.TRANSLUCENT)
                values.put(LegacyShaderTranslator.SHADOW_ALPHA_REFERENCE, UniformBlockWriter.floats(0.0001f));
            sceneUniforms.put(layer, Map.copyOf(values));
        }
        return sceneUniforms;
    }

    /**
     * Encodes the uniforms of a program: what the draw works out itself, then the fog, then what the whole frame shares.
     *
     * @param own answers null for everything else
     */
    static byte[] encode(dev.unifiedrenderer.compiler.LegacyShaderTranslator.UniformBlock block, String program,
                         java.util.function.Function<String, UniformBlockWriter.Value> own, Map<String, UniformBlockWriter.Value> shared) {
        var writer = new UniformBlockWriter(block);
        for (var member : block.members()) {
            String name = member.name();
            var value = own.apply(name);
            if (value == null) value = fog(name);
            if (value == null) value = shared.get(name);
            if (value == null) throw missing(name, program);
            writer.set(name, matching(member.type().glslType(), value));
        }
        return writer.copyBytes();
    }

    /** OpenGL sets a truth value and a whole number with the same call, so a pack may declare either as the other. */
    private static UniformBlockWriter.Value matching(String type, UniformBlockWriter.Value value) {
        if (type.equals("int") && value instanceof UniformBlockWriter.BoolValue flag) return UniformBlockWriter.ints(flag.components()[0] ? 1 : 0);
        if (type.equals("bool") && value instanceof UniformBlockWriter.IntValue whole) return UniformBlockWriter.bools(whole.components()[0] != 0);
        return value;
    }

    /** The members of gl_Fog that packs read; Iris fills them from the fog of the surroundings in every pass. Null for other names. */
    static UniformBlockWriter.Value fog(String name) {
        if (!name.startsWith("urTranslator_fog_")) return null;
        var fog = java.util.Objects.requireNonNull(net.minecraft.client.Minecraft.getInstance().gameRenderer.gameRenderState()
                .levelRenderState.cameraRenderState.fogData, "Missing rendered fog");
        return switch (name) {
            case "urTranslator_fog_start" -> UniformBlockWriter.floats(fogDistance(fog.environmentalStart));
            case "urTranslator_fog_end" -> UniformBlockWriter.floats(fogDistance(fog.environmentalEnd));
            case "urTranslator_fog_scale" -> UniformBlockWriter.floats(fogScale(fog.environmentalStart, fog.environmentalEnd));
            default -> null;
        };
    }

    /**
     * Vanilla eases rain fog by the frame's tick delta. After a frame longer than about half a second that overshoots,
     * so a live interval can be reversed, empty or not finite for a few frames. A reversed interval keeps its negative
     * scale, as 1 / (end - start) gives; one with no usable scale means no fog.
     */
    static float fogScale(float start, float end) {
        float scale = 1.0f / (end - start);
        return Float.isFinite(start) && Float.isFinite(scale) ? scale : 0;
    }

    static float fogDistance(float distance) { return Float.isFinite(distance) ? distance : 0; }

    private static Matrix4f matrix(UniformBlockWriter.Value input) {
        return new Matrix4f().set(((UniformBlockWriter.FloatValue) input).components());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
