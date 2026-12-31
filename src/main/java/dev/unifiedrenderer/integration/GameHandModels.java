package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Hand;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.unifiedrenderer.integration.mixin.HandBobAccess;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import org.joml.Matrix4f;

import java.util.List;
import java.util.Set;

/**
 * Stages the first-person hand from its own submission, as Iris 1.11.7 does in {@code HandRenderer.renderSolid}.
 *
 * <p>As in Iris: the hand items are submitted with an identity
 * pose and model view, and the projection is {@code diag(1, 1, 0.125) + m32 0.4375} applied to a 0.05-near
 * perspective at the HUD field of view, followed by the hurt and (when enabled) view bobbing.
 */
final class GameHandModels implements AutoCloseable {
    static final float NEAR = 0.05f;
    static final float DEPTH_SCALE = 0.125f;
    static final float DEPTH_OFFSET = 0.4375f;

    /** @param translucentHands the hands, by name, that hold a translucent block */
    record Capture(String status, String reason, List<GameFeatureInputs.FeatureDraw> draws, Matrix4f projection,
                   String mainHand, String offHand, Set<String> translucentHands) {
        boolean translucent(GameFeatureInputs.FeatureDraw draw) { return translucentHands.contains(draw.owner().hand()); }
    }

    private final RenderBuffers buffers = new RenderBuffers(1);
    private final SubmitNodeStorage submits = new SubmitNodeStorage();
    private final FeatureRenderDispatcher features;
    private final Projection perspective = new Projection();

    GameHandModels(Minecraft client) {
        features = new FeatureRenderDispatcher(buffers, client.getModelManager(), client.getAtlasManager(),
                client.font, client.gameRenderer.gameRenderState());
    }

    Capture capture(MinecraftFrameInputs.Snapshot frame) {
        var client = Minecraft.getInstance();
        var renderer = client.gameRenderer;
        var level = renderer.gameRenderState().levelRenderState;
        ItemStack mainItem = Hand.main(renderer), offItem = Hand.off(renderer);
        String main = mainItem.toString(), off = offItem.toString();
        String skipped = gate(client);
        if (skipped != null) return new Capture("SKIPPED", skipped, List.of(), null, main, off, Set.of());
        var camera = level.cameraRenderState;
        perspective.setupPerspective(NEAR, camera.depthFar, camera.hudFov, client.getWindow().getWidth(), client.getWindow().getHeight());
        var projection = new Matrix4f().m22(DEPTH_SCALE).m32(DEPTH_OFFSET).mul(perspective.getMatrix(new Matrix4f()));
        var bob = new PoseStack();
        var access = (HandBobAccess) renderer;
        access.unifiedRenderer$bobHurt(camera, bob);
        if (client.options.bobView().get()) access.unifiedRenderer$bobView(camera, bob);
        projection.mul(bob.last().pose());
        float partial = client.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        var draws = GameFeatureInputs.captureHandModels(frame, () -> {
            var view = RenderSystem.getModelViewStack();
            view.pushMatrix().identity();
            try {
                Hand.submit(renderer, partial, submits);
                try (var prepared = features.prepareFrame(submits)) {
                    // The staging hooks collect the vertices during prepareFrame.
                    GameFeatureInputs.preparedOrder(submits, prepared);
                }
            } finally {
                view.popMatrix();
                buffers.endFrame();
            }
        });
        return new Capture(draws.isEmpty() ? "EMPTY" : "LIVE", draws.isEmpty() ? "No hand geometry" : "",
                draws, projection, main, off, translucentHands(client, mainItem, offItem));
    }

    /** Iris's isHandTranslucent: a block whose own model has a translucent material. */
    private static Set<String> translucentHands(Minecraft client, ItemStack main, ItemStack off) {
        boolean inMain = translucent(client, main), inOff = translucent(client, off);
        if (!inMain && !inOff) return Set.of();
        return inMain && inOff ? Set.of(InteractionHand.MAIN_HAND.name(), InteractionHand.OFF_HAND.name())
                : Set.of((inMain ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND).name());
    }

    private static boolean translucent(Minecraft client, ItemStack stack) {
        return stack.getItem() instanceof BlockItem block
                && client.getModelManager().getBlockStateModelSet().get(block.getBlock().defaultBlockState()).hasMaterialFlag(1);
    }

    /** Iris's {@code canRender} conditions, in its order; null when the hand is drawn. */
    private static String gate(Minecraft client) {
        var camera = client.gameRenderer.mainCamera();
        if (camera.isDetached()) return "camera detached";
        if (!(camera.entity() instanceof net.minecraft.world.entity.player.Player)) return "camera entity is not a player";
        if (camera.isPanoramicMode()) return "panoramic camera";
        if (client.gui.hud.isHidden()) return "HUD hidden";
        if (camera.entity() instanceof LivingEntity living && living.isSleeping()) return "sleeping";
        if (client.gameMode != null && client.gameMode.getPlayerMode() == GameType.SPECTATOR) return "spectator";
        return null;
    }

    @Override public void close() {
        try {
            features.close();
        } finally {
            buffers.close();
        }
    }
}
