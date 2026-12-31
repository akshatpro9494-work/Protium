package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.pipeline.RenderTarget;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;

/**
 * What the test tools need from the mod: the tour, the made worlds and the image captures. They are a mod file of their own
 * and not part of the mod. {@link #ACTIVE} is null in a game without them.
 */
public interface TestTools {
    TestTools ACTIVE = find();

    /** At the start of every turn of the game's loop. */
    void beginIteration();

    void endIteration();

    void clientTick(Minecraft client);

    /** After the picture was drawn, before its commands are submitted. @param live whether this mod draws the world */
    void afterFrame(boolean live);

    void shutdown();

    /** Whether the player's keys and mouse are held back, so that a run looks where it was told to. */
    boolean holdsInput();

    /** The sections that the game compiles while this mod draws nothing. */
    ObjectArrayList<RenderSection> sectionsToCompile(LevelRenderer renderer);

    void outlineDrawn(RenderTarget target);

    void outlineFinished(RenderTarget target, boolean drawn);

    /** The pinned times of a comparison picture, or null while time goes on. */
    Clock clock();

    /** @param frame the pack's frame counter, or -1 before the world stands still */
    record Clock(int frame, float frameTime, float frameTimeCounter, long borderMillis, int dayMillis) {}

    private static TestTools find() {
        try {
            var tools = FabricLoader.getInstance().getEntrypoints("protium_test_tools", TestTools.class);
            return tools.isEmpty() ? null : tools.getFirst();
        } catch (RuntimeException | LinkageError noGame) {
            return null;
        }
    }

    /** The pinned times, or null in every normal game. */
    static Clock pinned() { return ACTIVE == null ? null : ACTIVE.clock(); }
}
