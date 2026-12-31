package dev.unifiedrenderer.game;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.world.item.ItemStack;

/** The player's own hands on the screen. See {@link Gpu}. */
public final class Hand {
    private Hand() {}

    public static ItemStack main(GameRenderer game) { return game.gameRenderState().levelRenderState.playerRenderState.firstPersonHandsAndItems.mainHandItem; }
    public static ItemStack off(GameRenderer game) { return game.gameRenderState().levelRenderState.playerRenderState.firstPersonHandsAndItems.offHandItem; }

    /** Submits both hands and what they hold, as the game does for its own picture. */
    public static void submit(GameRenderer game, float partial, SubmitNodeStorage submits) {
        var player = game.gameRenderState().levelRenderState.playerRenderState;
        game.firstPersonHandsAndItemsRenderer.submitHandsWithItems(partial, new PoseStack(), submits, player, player.firstPersonHandsAndItems);
    }
}
