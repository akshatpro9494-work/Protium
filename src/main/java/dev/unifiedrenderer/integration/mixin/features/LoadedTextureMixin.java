package dev.unifiedrenderer.integration.mixin.features;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.unifiedrenderer.integration.features.look.Look;
import net.minecraft.client.renderer.texture.TextureContents;
import net.minecraft.client.renderer.texture.TextureProvider;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** The pictures of menus take the colors of the look when they are loaded. */
@Mixin(targets = "net.minecraft.client.renderer.texture.TextureManager$Entry", remap = false)
abstract class LoadedTextureMixin {
    @Shadow @Final private Identifier identifier;

    @ModifyReturnValue(method = "loadContents", at = @At("RETURN"))
    private TextureProvider.IntermediaryResources unifiedRenderer$loaded(TextureProvider.IntermediaryResources contents) {
        if (contents instanceof TextureContents picture) Look.loaded(identifier, picture.image());
        return contents;
    }
}
