package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Resource packs made for Iris have files with capital letters in their names, which the game refuses and Iris loads. */
@Mixin(Identifier.class)
abstract class ResourceNamesMixin {
    @ModifyReturnValue(method = "validPathChar", at = @At("RETURN"), require = 1)
    private static boolean unifiedRenderer$capitals(boolean valid, char letter) {
        return valid || letter >= 'A' && letter <= 'Z' && RenderMode.CURRENT.rendersNatively();
    }

    /** The game's name for a block entity that has none, which must stay invalid. */
    @ModifyReturnValue(method = "isValidPath", at = @At("RETURN"), require = 1)
    private static boolean unifiedRenderer$noName(boolean valid, String path) {
        return valid && !path.equals("DUMMY");
    }
}
