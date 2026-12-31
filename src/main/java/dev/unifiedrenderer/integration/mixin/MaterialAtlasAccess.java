package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import dev.unifiedrenderer.integration.MaterialTextures;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/** What a material atlas shares with the atlas of its colors. */
@Mixin(TextureAtlas.class)
public interface MaterialAtlasAccess {
    @Accessor("animatedTexturesStates") List<SpriteContents.AnimationState> unifiedRenderer$states();
    @Invoker("uploadAnimationFrames") void unifiedRenderer$draw();

    @Mixin(SpriteContents.AnimationState.class)
    interface Phase {
        @Accessor("frame") int unifiedRenderer$frame();
        @Accessor("frame") void unifiedRenderer$frame(int frame);
        @Accessor("subFrame") int unifiedRenderer$subFrame();
        @Accessor("subFrame") void unifiedRenderer$subFrame(int subFrame);
        @Accessor("isDirty") void unifiedRenderer$dirty(boolean dirty);
    }

    @Mixin(SpriteContents.class)
    interface Levels {
        @Accessor("byMipLevel") void unifiedRenderer$setLevels(NativeImage[] levels);
    }

    @Mixin(TextureAtlas.class)
    abstract class Ticks {
        @Inject(method = "cycleAnimationFrames", at = @At("TAIL"))
        private void unifiedRenderer$moveMaterials(CallbackInfo callback) { MaterialTextures.moved((TextureAtlas) (Object) this); }
    }
}
