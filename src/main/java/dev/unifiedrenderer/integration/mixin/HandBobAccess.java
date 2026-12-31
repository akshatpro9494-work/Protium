package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The 26.3 view and hurt bobbing that the witnessed Iris hand projection folds in. */
@Mixin(value = GameRenderer.class, remap = false)
public interface HandBobAccess {
    @Invoker("bobHurt")
    void unifiedRenderer$bobHurt(CameraRenderState camera, PoseStack pose);

    @Invoker("bobView")
    void unifiedRenderer$bobView(CameraRenderState camera, PoseStack pose);
}
