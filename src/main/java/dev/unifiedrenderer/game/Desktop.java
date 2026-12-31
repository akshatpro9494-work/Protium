package dev.unifiedrenderer.game;

import net.minecraft.client.Options;
import com.mojang.blaze3d.Blaze3D;
import com.mojang.blaze3d.platform.Window;
import org.lwjgl.sdl.SDLVideo;

import java.nio.file.Path;

/** The window and the system around the game. See {@link Gpu}. */
public final class Desktop {
    private Desktop() {}

    /** How large the game writes its debug texts: -1 like the rest of the interface, 0 half of the largest that fits. */
    public static int debugScale(Options options) { return options.debugGuiScale().get(); }
    public static void open(Path folder) { Blaze3D.openPath(folder); }
    public static void minimize(Window window) { SDLVideo.SDL_MinimizeWindow(window.handle()); }
    public static void restore(Window window) { SDLVideo.SDL_RestoreWindow(window.handle()); }
    public static void fullscreen(Window window, boolean on) { window.setFullscreen(on); }
}
