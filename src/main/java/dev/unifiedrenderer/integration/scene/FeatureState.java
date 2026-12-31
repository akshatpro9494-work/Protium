package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.game.Gpu;
import dev.unifiedrenderer.game.Pipelines;
import com.mojang.renderpearl.api.pipeline.BlendEquation;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.unifiedrenderer.shader.runtime.FeatureProgram;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Fixed function state of a feature draw. Iris keeps the vanilla pipeline's state and lets shaders.properties change the
 * blending; so does this.
 *
 * @param writesColor vanilla's color mask, which Iris applies to draw buffer 0 only
 * @param blend       one entry per attachment, null for an attachment without blending
 */
public record FeatureState(int cull, int depthOp, boolean depthWrite, float biasSlope, float biasConstant,
                           boolean writesColor, List<Blend> blend) {
    public record Blend(int sourceColor, int destinationColor, int colorOp, int sourceAlpha, int destinationAlpha, int alphaOp) {
        private static Blend of(BlendFunction function) {
            BlendEquation color = function.color(), alpha = function.alpha();
            return new Blend(VulkanConst.toVk(color.sourceFactor()), VulkanConst.toVk(color.destFactor()), VulkanConst.toVk(color.op()),
                    VulkanConst.toVk(alpha.sourceFactor()), VulkanConst.toVk(alpha.destFactor()), VulkanConst.toVk(alpha.op()));
        }
    }

    /** Iris's own blending for gbuffers_spidereyes. */
    private static final Blend EYES = new Blend(VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_ADD,
            VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_ADD);
    private static final Blend TRANSLUCENT = new Blend(VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_OP_ADD,
            VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_OP_ADD);

    /** @param unblended the targets whose blending shaders.properties turns off for the program */
    public static FeatureState of(RenderPipeline pipeline, FeatureProgram program, List<Integer> targets, Set<Integer> unblended) {
        var depth = pipeline.getDepthStencilState();
        var color = Gpu.targets(pipeline).getFirst();
        boolean writes = Pipelines.writesColor(pipeline);
        var function = program == FeatureProgram.EYES ? EYES : color.blendFunction().map(Blend::of).orElse(null);
        // Witnessed for the boat's water mask, the one pipeline without color writes: the other buffers blend.
        if (!writes) function = TRANSLUCENT;
        var blend = new ArrayList<Blend>(targets.size());
        for (int target : targets) blend.add(unblended.contains(target) ? null : function);
        return new FeatureState(pipeline.isCull() ? VK_CULL_MODE_BACK_BIT : VK_CULL_MODE_NONE,
                depth == null ? VK_COMPARE_OP_ALWAYS : VulkanConst.toVk(depth.depthTest()), depth != null && depth.writeDepth(),
                depth == null ? 0 : depth.depthBiasScaleFactor(), depth == null ? 0 : depth.depthBiasConstant(),
                writes, java.util.Collections.unmodifiableList(blend));
    }

    public boolean biased() { return biasSlope != 0 || biasConstant != 0; }
    public boolean blended() { return blend.stream().anyMatch(java.util.Objects::nonNull); }
}
