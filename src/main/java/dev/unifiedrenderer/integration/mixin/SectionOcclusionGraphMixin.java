package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.LiveWorldRenderer;
import dev.unifiedrenderer.integration.ReusedLongSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The game copies the list of empty sections for each visibility search, about twice a second while the player moves. */
@Mixin(value = SectionOcclusionGraph.class, remap = false)
abstract class SectionOcclusionGraphMixin {
    /** Read only by the search that is under way; the game starts the next one after that has ended. */
    @Unique private ReusedLongSet unifiedRenderer$emptySections;

    @Redirect(method = "scheduleFullUpdate", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lit/unimi/dsi/fastutil/longs/LongOpenHashSet;clone()Lit/unimi/dsi/fastutil/longs/LongOpenHashSet;"), require = 1)
    private LongOpenHashSet unifiedRenderer$reuseCopy(LongOpenHashSet emptySections) {
        if (LiveWorldRenderer.instance() == null) return emptySections.clone();
        if (unifiedRenderer$emptySections == null) unifiedRenderer$emptySections = new ReusedLongSet();
        return unifiedRenderer$emptySections.copy(emptySections);
    }
}
