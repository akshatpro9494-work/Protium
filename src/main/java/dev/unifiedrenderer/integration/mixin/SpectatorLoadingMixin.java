package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The loading screen of a new world waits for the terrain around the player, but not for a spectator's. A spectator then sees
 * nothing but the fog color, which is black in the Nether until its first chunk is there. In PLAY it waits for everyone.
 */
@Mixin(targets = "net.minecraft.client.multiplayer.LevelLoadTracker$WaitingForPlayerChunk", remap = false)
abstract class SpectatorLoadingMixin {
    @Redirect(method = "isReady", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;isSpectator()Z"), require = 1)
    private boolean unifiedRenderer$waitForTerrain(LocalPlayer player) {
        return RenderMode.CURRENT != RenderMode.PLAY && player.isSpectator();
    }
}
