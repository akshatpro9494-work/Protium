package dev.unifiedrenderer.integration;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.Component;

/** Tells the player, not only the log, that the renderer draws less than they asked for. */
public final class PlayerNotice {
    private static final SystemToast.SystemToastId ID = new SystemToast.SystemToastId(10_000L);

    private PlayerNotice() {}

    /** Replaces a notice that is still on the screen. Nothing appears in captures. */
    public static void show(String message) {
        if (RenderMode.CURRENT == RenderMode.CAPTURE) return;
        SystemToast.addOrUpdate(Minecraft.getInstance().gui.toastManager(), ID, Component.literal("Protium"), Component.literal(message));
    }
}
