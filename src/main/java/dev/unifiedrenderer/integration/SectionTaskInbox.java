package dev.unifiedrenderer.integration;

import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/** The game's queue of sections to build, which also takes tasks without its lock. */
public interface SectionTaskInbox {
    void unifiedRenderer$leave(SectionRenderDispatcher.RenderSection.SectionTask task);
}
