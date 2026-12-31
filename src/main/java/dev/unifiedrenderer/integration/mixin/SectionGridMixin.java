package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * When the camera enters another section, the game compares the position of every section it holds with its new one, twice:
 * 100,000 of them at 32 chunks, although only one row changes. A column that lies in the area around the old center already
 * is where it belongs, so its sections are left out.
 */
@Mixin(value = RotatingSectionStorage.class, remap = false)
abstract class SectionGridMixin {
    @Shadow @Final private int radius;
    @Shadow private SectionPos centerSectionPos;

    /** The bound of the loop over the sections of one column. */
    @ModifyExpressionValue(method = "repositionCenter", at = @At(value = "FIELD",
            target = "Lnet/minecraft/client/RotatingSectionStorage;sectionGridSizeY:I"), require = 1, allow = 1)
    private int unifiedRenderer$onlyNewColumns(int height, @Local(ordinal = 3) int x, @Local(ordinal = 5) int z) {
        // Before the first move the center is Integer.MIN_VALUE.
        boolean stays = Math.abs((long) x - centerSectionPos.x()) <= radius && Math.abs((long) z - centerSectionPos.z()) <= radius;
        return stays && RenderMode.CURRENT.rendersNatively() ? 0 : height;
    }
}
