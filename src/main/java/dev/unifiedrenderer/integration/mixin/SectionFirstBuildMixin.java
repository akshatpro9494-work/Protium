package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.VisibleSections;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Notes when a section shows its first terrain; {@link SectionGraphMixin} says why. */
@Mixin(targets = "net.minecraft.client.renderer.chunk.SectionRenderDispatcher$RenderSection", remap = false)
abstract class SectionFirstBuildMixin {
    @Inject(method = "setSectionMesh", at = @At("RETURN"), require = 1)
    private void unifiedRenderer$firstBuild(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> before) {
        if (before.getReturnValue() == CompiledSectionMesh.UNCOMPILED) VisibleSections.grow();
    }
}
