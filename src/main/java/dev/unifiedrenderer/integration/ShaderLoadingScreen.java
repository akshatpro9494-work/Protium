package dev.unifiedrenderer.integration;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.gui.screens.Overlay;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;

/** The game's own loading picture, with a bar for the shaders, until these draw the world. Behind it the world gets ready. */
final class ShaderLoadingScreen extends Overlay {
    private static final int RED = 0xFFEF323D, BLACK = 0xFF000000, FADE_MILLIS = 350;

    /** What it waits for. */
    interface Loading {
        /** From 0 to 1. */
        float progress();
        boolean done();
        /** Whether the game stands still meanwhile, where it can. */
        boolean pausing();
    }

    private final Loading loading;
    private float progress;
    private long doneAt;

    ShaderLoadingScreen(Loading loading) { this.loading = loading; }

    /** Whether nothing below it can be seen. */
    boolean opaque() { return doneAt == 0; }

    @Override public boolean isPausing() { return doneAt == 0 && loading.pausing(); }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
        var mc = Minecraft.getInstance();
        long now = Util.getMillis();
        if (doneAt == 0 && loading.done()) doneAt = now;
        float shown = doneAt == 0 ? 1 : 1 - (float) (now - doneAt) / FADE_MILLIS;
        if (shown <= 0) {
            mc.gui.setOverlay(null);
            return;
        }
        // It never goes back, also when more work turns up.
        progress = Math.max(progress, Mth.lerp(.1f, progress, doneAt == 0 ? loading.progress() : 1));
        int width = graphics.guiWidth(), height = graphics.guiHeight(), white = ARGB.white(shown);
        graphics.nextStratum();
        graphics.fill(0, 0, width, height, ARGB.color((int) (shown * 255), mc.options.darkMojangStudiosBackground().get() ? BLACK : RED));
        // The two halves of the logo lie below each other in its picture.
        double size = Math.min(width * .75, height) * .25;
        int half = (int) (size * 2), top = height / 2 - (int) (size * .5), middle = width / 2;
        graphics.blit(net.minecraft.client.gui.GuiPipeline.MOJANG_LOGO, LoadingOverlay.MOJANG_STUDIOS_LOGO_LOCATION, middle - half, top, -.0625f, 0, half, (int) size, 120, 60, 120, 120, white);
        graphics.blit(net.minecraft.client.gui.GuiPipeline.MOJANG_LOGO, LoadingOverlay.MOJANG_STUDIOS_LOGO_LOCATION, middle, top, .0625f, 60, half, (int) size, 120, 60, 120, 120, white);
        int y = (int) (height * .8325), left = middle - half, right = middle + half;
        graphics.outline(left, y - 5, right - left, 10, white);
        graphics.fill(left + 2, y - 3, left + 2 + Math.round((right - left - 4) * progress), y + 3, white);
    }
}
