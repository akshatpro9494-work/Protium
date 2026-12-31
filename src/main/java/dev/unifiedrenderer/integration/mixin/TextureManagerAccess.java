package dev.unifiedrenderer.integration.mixin;

import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureProvider;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(value = TextureManager.class, remap = false)
public interface TextureManagerAccess {
    /** Each value is an {@link Entry}. */
    @Accessor("byPath") Map<Identifier, ?> unifiedRenderer$textures();

    @Mixin(targets = "net.minecraft.client.renderer.texture.TextureManager$Entry", remap = false)
    interface Entry {
        @Accessor("provider") TextureProvider<?, ?> unifiedRenderer$provider();
        /** Null before it is loaded. */
        @Accessor("current") TextureHandle unifiedRenderer$current();
    }
}
