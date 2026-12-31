package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.NativePresentation;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Test label on presented frames: which native stages ran, which are phase boundaries and which did not run. */
@Mixin(value = Hud.class, remap = false)
abstract class PresentationOverlayMixin {
    @Inject(method = "extractRenderState", at = @At("RETURN"), require = 1)
    private void unifiedRenderer$stageLabels(GuiGraphicsExtractor graphics, CallbackInfo callback) {
        var lines = NativePresentation.overlay();
        var mc = Minecraft.getInstance();
        if (lines.isEmpty()) return; // Hud runs only while the HUD is shown (F1 hides it).
        // Top right, clear of the test pattern's top-left check region and the vanilla HUD.
        int right = graphics.guiWidth() - 4, y = 4;
        for (var line : lines) {
            graphics.text(mc.font, line, right - mc.font.width(line), y, 0xFFFFFF55, true);
            y += mc.font.lineHeight + 1;
        }
    }
}
