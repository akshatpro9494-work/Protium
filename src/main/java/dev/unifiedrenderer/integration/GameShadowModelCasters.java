package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Models;
import dev.unifiedrenderer.game.WorldState;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.unifiedrenderer.integration.inputs.LegacyShadowCulling;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.shader.runtime.PackShadowRasterProgram.ModelRoutes;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;

import java.util.HashSet;
import java.util.List;

/** Builds a separate shadow submission from the loaded world and the selected pack's light frustum. */
final class GameShadowModelCasters implements AutoCloseable {
    record Capture(List<GameFeatureInputs.FeatureDraw> draws) {}

    private final RenderBuffers buffers = new RenderBuffers(1);
    private final SubmitNodeStorage submits = new SubmitNodeStorage();
    private final FeatureRenderDispatcher features;
    /** For callers whose terrain follows another rule than the light's view. */
    private final GameShadowCasters ownSelection = new GameShadowCasters();
    private final ProjectionMatrixBuffer lightProjection = new ProjectionMatrixBuffer("Overworld shadow features");

    GameShadowModelCasters(Minecraft client) {
        features = new FeatureRenderDispatcher(buffers, client.getModelManager(), client.getAtlasManager(),
                client.font, client.gameRenderer.gameRenderState());
    }

    static ProjectionType projectionType(Matrix4f projection) {
        // LegacyShadowInputs supports an orthographic light frustum only.
        if (!projection.isFinite() || !projection.isAffine())
            throw new IllegalArgumentException("Expected an orthographic light projection");
        return ProjectionType.ORTHOGRAPHIC;
    }

    /** @param terrain the meshes with block entities that this frame's light sees; null to search for them */
    Capture capture(MinecraftFrameInputs.Snapshot frame, Matrix4f shadowView, Matrix4f projection, ModelRoutes routes, List<CompiledSectionMesh> terrain) {
        var client = Minecraft.getInstance();
        if (terrain == null && routes.blockEntities()) {
            ownSelection.select(client.levelRenderer, frame);
            ownSelection.drawable();
            terrain = ownSelection.blockEntities();
        }
        var meshes = terrain;
        var culling = GameShadowInputs.cullingFor(frame);
        var draws = GameFeatureInputs.captureShadowModels(frame, () -> {
            var view = RenderSystem.getModelViewStack();
            var previousBuffer = RenderSystem.getProjectionMatrixBuffer();
            var previousType = RenderSystem.getProjectionType();
            view.pushMatrix().identity();
            try {
                // LayeringTransform queries the current projection when preparing armor.
                // Keep the game camera and its own projection backup untouched.
                RenderSystem.setProjectionMatrix(lightProjection.getBuffer(projection), projectionType(projection));
                submit(client, shadowView, routes, culling, meshes);
                try (var prepared = features.prepareFrame(submits)) {
                    GameFeatureInputs.preparedOrder(submits, prepared);
                }
            } finally {
                RenderSystem.setProjectionMatrix(previousBuffer, previousType);
                view.popMatrix();
                buffers.endFrame();
            }
        });
        return new Capture(draws);
    }

    private void submit(Minecraft client, Matrix4f shadowView, ModelRoutes routes,
                        LegacyShadowCulling culling, List<CompiledSectionMesh> terrain) {
        var level = client.level;
        var renderer = client.levelRenderer;
        var area = renderer.viewArea();
        var state = client.gameRenderer.gameRenderState().levelRenderState;
        var camera = state.cameraRenderState;
        var eye = camera.pos;
        float partial = WorldState.partial(state);
        var pose = new PoseStack();
        pose.mulPose(shadowView);

        if (routes.entities()) {
            var entities = client.getEntityRenderDispatcher();
            var shadowFrustum = new Frustum(new Matrix4f(), new Matrix4f()) {
                @Override public boolean isVisible(AABB box) {
                    return culling.entityBoxVisible(box);
                }
            };
            var seen = new HashSet<Integer>();
            for (var entity : level.entitiesForRendering()) {
                // Iris renders every entity in the shadow frustum; FeatureRoutes knows which pipelines cast.
                if (entity instanceof Player player && player.isSpectator() || !seen.add(entity.getId())) continue;
                var position = entity.blockPosition();
                var section = area.getRenderSectionAt(position);
                boolean shadowVisible = Models.shown(entities, entity, shadowFrustum, eye,
                        WorldState.partial(state)) || entity.hasIndirectPassenger(client.player);
                boolean ready = level.isOutsideBuildHeight(position.getY())
                        || section != null && section.sectionMesh.get() != CompiledSectionMesh.UNCOMPILED;
                boolean selected = shadowVisible && ready;
                var model = selected ? entities.extractEntity(entity,
                        client.getDeltaTracker().getGameTimeDeltaPartialTick(!level.tickRateManager().isEntityFrozen(entity))) : null;
                if (model != null) submitEntity(entity.getUUID().toString(), model, entities, camera, pose);
            }
        } else if (routes.player()) {
            // As in Iris: only the player and what they ride, wherever the light's view ends.
            var entities = client.getEntityRenderDispatcher();
            var player = client.player;
            float ticks = client.getDeltaTracker().getGameTimeDeltaPartialTick(false);
            if (!player.isSpectator() && !player.isInvisible())
                submitEntity(player.getUUID().toString(), entities.extractEntity(player, ticks), entities, camera, pose);
            var vehicle = player.getVehicle();
            if (vehicle != null) submitEntity(vehicle.getUUID().toString(), entities.extractEntity(vehicle, ticks), entities, camera, pose);
        }

        if (routes.blockEntities()) {
            var blocks = renderer.blockEntityRenderDispatcher();
            var seen = new HashSet<BlockPos>();
            // Every section block entity casts in Iris; unsupported pipelines are filtered later.
            for (var mesh : terrain)
                for (var block : mesh.getRenderableBlockEntities()) submitBlockEntity(block, seen, blocks, eye, pose, camera, partial);
            // Iris's shadow pass draws only section block entities: the beacon beam (a global one) casts nothing (iris-det-m3).
        }
    }

    private void submitEntity(String key, EntityRenderState model, EntityRenderDispatcher entities, CameraRenderState camera, PoseStack pose) {
        GameFeatureInputs.submitShadowModel(key, () -> entities.submit(model, camera, model.x - camera.pos.x,
                model.y - camera.pos.y, model.z - camera.pos.z, pose, submits));
    }

    private void submitBlockEntity(net.minecraft.world.level.block.entity.BlockEntity block, HashSet<BlockPos> seen,
            net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher blocks, net.minecraft.world.phys.Vec3 eye,
            com.mojang.blaze3d.vertex.PoseStack pose, net.minecraft.client.renderer.state.level.CameraRenderState camera, float partial) {
        if (!seen.add(block.getBlockPos())) return;
        var model = blocks.tryExtractRenderState(block, partial, null, false);
        if (model == null) return;
        var pos = model.blockPos;
        pose.pushPose();
        try {
            pose.translate(pos.getX() - eye.x, pos.getY() - eye.y, pos.getZ() - eye.z);
            GameFeatureInputs.submitShadowModel("block:" + pos.asLong(), () -> blocks.submit(model, pose, submits, camera));
        } finally {
            pose.popPose();
        }
    }

    @Override public void close() {
        try {
            features.close();
        } finally {
            try {
                lightProjection.close();
            } finally {
                buffers.close();
            }
        }
    }
}
