package dev.unifiedrenderer.integration.mixin.features;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.unifiedrenderer.integration.features.look.Glass;
import dev.unifiedrenderer.integration.features.look.Look;
import net.minecraft.client.Options;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The light and the dark look of screens; see {@link Look}. */
@Mixin(value = Screen.class, remap = false)
abstract class LookMixin {
    @Inject(method = "extractRenderStateWithTooltipAndSubtitles", at = @At("HEAD"))
    private void unifiedRenderer$begin(GuiGraphicsExtractor graphics, CallbackInfo callback) { Look.begin(graphics); }

    @Inject(method = "extractRenderStateWithTooltipAndSubtitles", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;extractDeferredElements()V"))
    private void unifiedRenderer$end(GuiGraphicsExtractor graphics, CallbackInfo callback) { Look.end(); }

    @Inject(method = "extractRenderStateWithTooltipAndSubtitles", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;extractDeferredElements()V", shift = At.Shift.AFTER))
    private void unifiedRenderer$over(GuiGraphicsExtractor graphics, CallbackInfo callback) { Look.over(); }

    @Mixin(value = GuiGraphicsExtractor.class, remap = false)
    abstract static class Drawing {
        @Inject(method = "blurBeforeThisStratum", at = @At("TAIL"))
        private void unifiedRenderer$blurred(CallbackInfo callback) { Look.blurred(); }

        @Inject(method = "innerBlit(Lnet/minecraft/client/gui/GuiPipeline;Lnet/minecraft/resources/Identifier;IIIIFFFFI)V", at = @At("HEAD"))
        private void unifiedRenderer$texture(net.minecraft.client.gui.GuiPipeline pipeline, Identifier texture, int left, int right, int top, int bottom, float u0, float u1, float v0, float v1, int color, CallbackInfo callback) { Look.texture((GuiGraphicsExtractor) (Object) this, texture, left, top, right, bottom); }

        @Inject(method = "blitSprite(Lnet/minecraft/client/gui/GuiPipeline;Lnet/minecraft/resources/Identifier;IIIII)V", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$sprite(net.minecraft.client.gui.GuiPipeline pipeline, Identifier sprite, int x, int y, int width, int height, int color, CallbackInfo callback) {
            if (Look.sprite((GuiGraphicsExtractor) (Object) this, sprite, x, y, width, height, color)) callback.cancel();
        }

        @ModifyVariable(method = "fill(Lnet/minecraft/client/gui/GuiPipeline;IIIII)V", at = @At("HEAD"), argsOnly = true, ordinal = 4)
        private int unifiedRenderer$fill(int color) { return Look.fill(color); }
    }

    @Mixin(targets = "net.minecraft.client.gui.GuiGraphicsExtractor$ScissorStack", remap = false)
    abstract static class Clipping {
        @Shadow public abstract ScreenRectangle peek();
        @Inject(method = {"push", "pop"}, at = @At("RETURN"))
        private void unifiedRenderer$clip(CallbackInfo callback) { Look.clip(peek()); }
    }

    @Mixin(value = GuiRenderState.class, remap = false)
    abstract static class Texts {
        @ModifyVariable(method = "addText", at = @At("HEAD"), argsOnly = true)
        private GuiTextRenderState unifiedRenderer$text(GuiTextRenderState text) { return Look.text(text); }
    }

    @Mixin(value = {AbstractButton.class, AbstractSliderButton.class}, remap = false)
    abstract static class Buttons {
        @WrapMethod(method = "extractWidgetRenderState")
        private void unifiedRenderer$button(GuiGraphicsExtractor graphics, Operation<Void> original) {
            Look.button(1);
            original.call(graphics);
            Look.button(-1);
        }
    }

    @Mixin(value = GuiRenderer.class, remap = false)
    abstract static class Behind {
        @Inject(method = "draw", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;processBlurEffect()V"))
        private void unifiedRenderer$behind(CallbackInfo callback) { Glass.menu(false); }

        @Inject(method = "draw", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;processBlurEffect()V", shift = At.Shift.AFTER))
        private void unifiedRenderer$blurred(CallbackInfo callback) { Glass.menu(true); }

        @Inject(method = "draw", at = @At("HEAD"))
        private void unifiedRenderer$world(CallbackInfo callback) { Glass.world(); }
    }

    @Mixin(value = Options.class, remap = false)
    abstract static class Blur {
        @ModifyReturnValue(method = "getMenuBackgroundBlurriness", at = @At("RETURN"))
        private int unifiedRenderer$blur(int chosen) { return Look.blur(chosen); }
    }
}
