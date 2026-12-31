package dev.unifiedrenderer.integration.scene;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.function.Function;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.world.item.ItemDisplayContext;

/** What Fabric's own submissions of items and of block models have; the defaults stand for what the other kind lacks. */
public interface FabricSubmit {
    PoseStack.Pose pose();
    int lightCoords();
    int overlayCoords();
    /** Items only. */
    default ItemDisplayContext displayContext() { return null; }
    /** Block models only. */
    default int tintColor() { return 0; }
    default Function<ChunkSectionLayer, RenderType> renderTypeFunction() { return layer -> null; }
}
