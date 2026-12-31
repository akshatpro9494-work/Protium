package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.unifiedrenderer.game.Models;
import dev.unifiedrenderer.integration.NativePresentation;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.FeatureRendererMap;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import net.minecraft.client.renderer.feature.GizmoFeatureRenderer;
import net.minecraft.client.renderer.feature.LeashFeatureRenderer;
import net.minecraft.client.renderer.feature.ShapeOutlineFeatureRenderer;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import com.mojang.renderpearl.api.commands.RenderPass;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

/** Says who submitted outlines and leashes, and lets debug shapes be drawn over a finished image. */
@Mixin(value = ShapeOutlineFeatureRenderer.class, remap = false)
abstract class LineFeatureEmissionMixin {
    // The type is the last thing read of a submission before its builder opens.
    @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/ShapeOutlineFeatureRenderer$Submit;renderType()Lnet/minecraft/client/renderer/rendertype/RenderType;"))
    private RenderType unifiedRenderer$beginOutline(ShapeOutlineFeatureRenderer.Submit submit) {
        if (GameFeatureInputs.capturing()) GameFeatureInputs.beginEmission(submit, submit.pose(), "OUTLINE", null, null, null, null);
        return submit.renderType();
    }

    @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/phys/shapes/VoxelShape;forAllEdges(Lnet/minecraft/world/phys/shapes/Shapes$DoubleLineConsumer;)V"))
    private void unifiedRenderer$endOutline(VoxelShape shape, Shapes.DoubleLineConsumer lines) {
        boolean rendered = false;
        try {
            shape.forAllEdges(lines);
            rendered = true;
        } finally {
            if (GameFeatureInputs.capturing()) GameFeatureInputs.endEmission(rendered);
        }
    }

    @Mixin(value = LeashFeatureRenderer.class, remap = false)
    abstract static class Leash {
        @Shadow private void prepare(LeashFeatureRenderer.Submit submit) { throw new AssertionError(); }

        @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/feature/LeashFeatureRenderer;prepare(Lnet/minecraft/client/renderer/feature/LeashFeatureRenderer$Submit;)V"))
        private void unifiedRenderer$prepareLeash(LeashFeatureRenderer renderer, LeashFeatureRenderer.Submit submit) {
            boolean capture = GameFeatureInputs.capturing() && GameFeatureInputs.beginEmission(submit, submit.pose(), "LEASH", 0);
            boolean rendered = false;
            try {
                prepare(submit);
                rendered = true;
            } finally {
                if (capture) GameFeatureInputs.endEmission(rendered);
            }
        }
    }

    @Mixin(value = GizmoFeatureRenderer.class, remap = false)
    abstract static class Gizmo {
        @Inject(method = "buildGroup", at = @At("HEAD"))
        private void unifiedRenderer$leaveToTheGame(CallbackInfo callback) { GameFeatureInputs.overlayGroup(); }
    }

    @Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedGroup", remap = false)
    interface Group {
        @Accessor("featureType") FeatureRendererType<?> unifiedRenderer$type();
        @Invoker("execute") void unifiedRenderer$execute(FeatureFrameContext context, OitStage stage, RenderPass pass,
                                                         FeatureRendererMap renderers, List<?> submits);
    }

    @Mixin(value = FeatureRenderDispatcher.class, remap = false)
    interface Renderers {
        @Accessor("featureRenderers") FeatureRendererMap unifiedRenderer$featureRenderers();
    }

    @Mixin(value = FeatureRenderDispatcher.PreparedFrame.class, remap = false)
    abstract static class Overlay implements NativePresentation.DebugShapes {
        @Shadow private FeatureFrameContext context;
        @Shadow private SubmitNodeStorage submitNodeStorage;
        @Shadow @Final private List<?> allSubmits;
        @Shadow @Final private Map<FeatureRenderPhase<?>, List<?>> groupsByPhase;
        @Shadow @Final private Map<FeatureRendererType<?>, List<?>> groupsByFeature;
        @Shadow(aliases = "this$0") @Final private FeatureRenderDispatcher this$0;

        @Override public boolean unifiedRenderer$any() { return groupsByFeature.containsKey(GizmoFeatureRenderer.TYPE); }

        @Override public void unifiedRenderer$draw(RenderTarget screen, boolean onTop) {
            try (var pass = Gpu.pass(RenderSystem.getDevice().createCommandEncoder(), () -> "Debug shapes over the native image",
                    screen.getColorTextureView(), screen.getDepthTextureView(), onTop ? OptionalDouble.of(0) : OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                for (var submits : submitNodeStorage.getSubmitsPerOrder().values()) {
                    if (!onTop) unifiedRenderer$draw(submits.solid, pass);
                    unifiedRenderer$draw(Models.shapes(submits, onTop), pass);
                }
            }
        }

        private void unifiedRenderer$draw(FeatureRenderPhase<?> phase, RenderPass pass) {
            for (var candidate : groupsByPhase.getOrDefault(phase, List.of())) {
                var group = (Group) candidate;
                if (group.unifiedRenderer$type() == GizmoFeatureRenderer.TYPE) group.unifiedRenderer$execute(context, null, pass,
                        ((Renderers) this$0).unifiedRenderer$featureRenderers(), allSubmits);
            }
        }
    }
}
