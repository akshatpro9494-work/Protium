package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.feature.TextFeatureRenderer;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Attributes the glyph quads of each text submit to its owner, like the model and item emission hooks. */
@Mixin(value = TextFeatureRenderer.class, remap = false)
abstract class TextFeatureEmissionMixin {
    private static final String RENDER_TEXT = "Lnet/minecraft/client/renderer/feature/TextFeatureRenderer;renderText("
            + "Lnet/minecraft/client/gui/Font;Lnet/minecraft/client/renderer/feature/TextFeatureRenderer$GlyphRenderer;"
            + "Lnet/minecraft/client/renderer/feature/TextFeatureRenderer$Content$Text;)V";
    /** The background of a text display, which is a submission of its own. */
    private static final String BACKGROUND = "Lnet/minecraft/client/renderer/feature/TextFeatureRenderer$GlyphRenderer;"
            + "acceptRenderable(Lnet/minecraft/client/gui/font/TextRenderable;)V";
    @Unique private TextFeatureRenderer.Submit unifiedRenderer$submit;
    @Unique private boolean unifiedRenderer$emitting;

    @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/TextFeatureRenderer$Submit;pose()Lorg/joml/Matrix4fc;"))
    private Matrix4fc unifiedRenderer$currentSubmit(TextFeatureRenderer.Submit submit) {
        unifiedRenderer$submit = submit;
        return submit.pose();
    }

    @Inject(method = "buildGroup", at = {@At(value = "INVOKE", target = RENDER_TEXT), @At(value = "INVOKE", target = BACKGROUND)})
    private void unifiedRenderer$beginText(CallbackInfo callback) {
        var submit = unifiedRenderer$submit;
        unifiedRenderer$emitting = submit != null && GameFeatureInputs.capturing()
                && GameFeatureInputs.beginEmission(submit, submit.pose(), "TEXT", submit.lightCoords());
    }

    @Inject(method = "buildGroup", at = {@At(value = "INVOKE", target = RENDER_TEXT, shift = At.Shift.AFTER),
            @At(value = "INVOKE", target = BACKGROUND, shift = At.Shift.AFTER)})
    private void unifiedRenderer$endText(CallbackInfo callback) {
        if (unifiedRenderer$emitting) GameFeatureInputs.endEmission(true);
        unifiedRenderer$emitting = false;
    }
}
