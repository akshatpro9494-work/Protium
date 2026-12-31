package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.SectionTaskInbox;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionTaskDynamicQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Hands new building tasks over without waiting for the queue's lock, see {@link SectionTaskQueueMixin}. */
@Mixin(value = SectionRenderDispatcher.class, remap = false)
abstract class SectionScheduleMixin {
    @Redirect(method = "schedule", require = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/SectionTaskDynamicQueue;add(Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$SectionTask;)V"))
    private void unifiedRenderer$leave(SectionTaskDynamicQueue queue, SectionRenderDispatcher.RenderSection.SectionTask task) {
        if (RenderMode.CURRENT.rendersNatively()) ((SectionTaskInbox) (Object) queue).unifiedRenderer$leave(task);
        else queue.add(task);
    }
}
