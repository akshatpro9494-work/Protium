package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.GameShadowCasters;
import dev.unifiedrenderer.integration.LiveWorldRenderer;
import dev.unifiedrenderer.integration.TestTools;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Allows a selected shadow caster into the game's dirty-section extraction without changing its scene visibility list. */
@Mixin(value = LevelExtractor.class, remap = false)
abstract class ShadowSectionExtractionMixin implements GameShadowCasters.UpdateAccess {
    @Override
    @Accessor("sectionUpdateTracker")
    public abstract SectionUpdateTracker unifiedRenderer$shadowSectionUpdates();

    @Redirect(method = "extract", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;visibleSections()Lit/unimi/dsi/fastutil/objects/ObjectArrayList;"), require = 1)
    private ObjectArrayList<RenderSection> unifiedRenderer$includeShadowSections(LevelRenderer renderer) {
        if (LiveWorldRenderer.instance() != null) return LiveWorldRenderer.instance().sectionsToCompile(renderer);
        return TestTools.ACTIVE != null ? TestTools.ACTIVE.sectionsToCompile(renderer) : renderer.visibleSections();
    }

    @Mixin(value = ViewArea.class, remap = false)
    interface Sections extends GameShadowCasters.SectionAccess {
        @Override
        @Accessor("sections")
        RotatingSectionStorage<RenderSection> unifiedRenderer$shadowSections();
    }
}
