package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.SectionTaskInbox;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionTaskDynamicQueue;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Every building thread scans the whole queue for its next section while it holds the queue's lock. After F3+A the render
 * thread adds thousands of sections one by one and waited for such a scan again and again. It now leaves them in an inbox
 * without a lock, and the next scan takes them over first, in the same order.
 */
@Mixin(value = SectionTaskDynamicQueue.class, remap = false)
abstract class SectionTaskQueueMixin implements SectionTaskInbox {
    @Shadow @Final private List<SectionRenderDispatcher.RenderSection.SectionTask> tasks;
    @Unique private final Queue<SectionRenderDispatcher.RenderSection.SectionTask> unifiedRenderer$inbox = new ConcurrentLinkedQueue<>();

    @Override public void unifiedRenderer$leave(SectionRenderDispatcher.RenderSection.SectionTask task) { unifiedRenderer$inbox.add(task); }

    @Inject(method = "poll", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$beforePoll(Vec3 camera, CallbackInfoReturnable<SectionRenderDispatcher.RenderSection.SectionTask> callback) { unifiedRenderer$takeOver(); }

    @Inject(method = "clear", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$beforeClear(CallbackInfo callback) { unifiedRenderer$takeOver(); }

    @Inject(method = "size", at = @At("RETURN"), cancellable = true, require = 1)
    private void unifiedRenderer$withInbox(CallbackInfoReturnable<Integer> callback) {
        if (!unifiedRenderer$inbox.isEmpty()) callback.setReturnValue(callback.getReturnValueI() + unifiedRenderer$inbox.size());
    }

    /** Only under the queue's lock, which its synchronized methods hold. */
    @Unique private void unifiedRenderer$takeOver() {
        for (var task = unifiedRenderer$inbox.poll(); task != null; task = unifiedRenderer$inbox.poll()) tasks.add(task);
    }
}
