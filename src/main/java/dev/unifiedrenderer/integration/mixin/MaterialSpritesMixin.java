package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.unifiedrenderer.integration.MaterialTextures;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.renderer.texture.atlas.SpriteSource;
import net.minecraft.client.renderer.texture.atlas.sources.DirectoryLister;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.function.BiConsumer;

/** Keeps material maps out of the game's own atlases: they would only push the colors into a larger one. */
@Mixin(DirectoryLister.class)
abstract class MaterialSpritesMixin {
    @ModifyArg(method = "run", at = @At(value = "INVOKE", target = "Ljava/util/Map;forEach(Ljava/util/function/BiConsumer;)V", remap = false))
    private BiConsumer<Identifier, Resource> unifiedRenderer$withoutMaterials(BiConsumer<Identifier, Resource> add,
                                                                              @Local(argsOnly = true) ResourceManager resources) {
        if (!RenderMode.CURRENT.rendersNatively()) return add;
        return (file, resource) -> {
            if (!MaterialTextures.belongsToColor(file, resources)) add.accept(file, resource);
        };
    }
}
