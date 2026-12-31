package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.VisibleSections;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ChunkLoadingRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;

/**
 * A full search for the visible sections works on copies that the game makes when it queues the search. The game passes
 * later changes on only once the search has started, so a section that changes while the search waits for a worker
 * stays out of the new result. These sections are passed on when the search is done.
 * <p>
 * While terrain is being built, the search grows from each finished section. What it finds then depends on the order in
 * which they finish, and it can leave out whole hilltops until the player moves a few blocks. So it is repeated once
 * after new terrain is there and quiet.
 */
@Mixin(value = SectionOcclusionGraph.class, remap = false)
abstract class SectionGraphMixin {
    @Shadow private Future<?> fullUpdateTask;
    @Shadow private volatile BlockingQueue<RenderSection> nextSectionsToPropagateFrom;
    @Shadow public abstract void schedulePropagationFrom(RenderSection section);
    @Shadow public abstract void invalidate();

    @Unique private final ConcurrentLinkedQueue<RenderSection> unifiedRenderer$missed = new ConcurrentLinkedQueue<>();

    @Inject(method = "schedulePropagationFrom", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$remember(RenderSection section, CallbackInfo callback) {
        var search = fullUpdateTask;
        if (search != null && nextSectionsToPropagateFrom == null && !search.isDone() && RenderMode.CURRENT.rendersNatively()) unifiedRenderer$missed.add(section);
    }

    @Inject(method = "update", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$passOn(CameraRenderState camera, int fov, ChunkLoadingRenderState chunks, CallbackInfo callback) {
        // A reset takes the search away, and a new one follows it.
        var search = fullUpdateTask;
        if (!chunks.addedLoadedChunks.isEmpty()) VisibleSections.grow();
        if (search != null && !search.isDone()) return;
        if (RenderMode.CURRENT.rendersNatively() && VisibleSections.repeat(unifiedRenderer$nothingWaits())) invalidate();
        if (unifiedRenderer$missed.isEmpty()) return;
        for (RenderSection section; (section = unifiedRenderer$missed.poll()) != null; ) {
            VisibleSections.passedOn++;
            schedulePropagationFrom(section);
        }
    }

    @Inject(method = "waitAndReset", at = @At("RETURN"), require = 1)
    private void unifiedRenderer$forget(ViewArea area, CallbackInfo callback) { unifiedRenderer$missed.clear(); }

    @Unique
    private static boolean unifiedRenderer$nothingWaits() {
        var dispatcher = net.minecraft.client.Minecraft.getInstance().levelRenderer.sectionRenderDispatcher();
        return dispatcher != null && dispatcher.isQueueEmpty();
    }
}
