package dev.unifiedrenderer.integration.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import dev.unifiedrenderer.integration.WorldBorderGeometry;
import net.minecraft.client.renderer.WorldBorderRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.nio.ByteBuffer;

/** Keeps a CPU copy of the world border mesh so the native pack route draws exactly the vanilla geometry. */
@Mixin(value = WorldBorderRenderer.class, remap = false)
public abstract class WorldBorderGeometryMixin implements WorldBorderGeometry {
    @Shadow private double lastMinX;
    @Shadow private double lastMinZ;
    @Unique private byte[] unifiedRenderer$vertices;

    @Redirect(method = "rebuildWorldBorderBuffer", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;writeToBuffer(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Ljava/nio/ByteBuffer;)V"))
    private void unifiedRenderer$keepVertices(CommandEncoder encoder, GpuBufferSlice slice, ByteBuffer data) {
        var copy = new byte[data.remaining()];
        data.duplicate().get(copy);
        unifiedRenderer$vertices = copy;
        encoder.writeToBuffer(slice, data);
    }

    @Override public byte[] unifiedRenderer$borderVertices() { return unifiedRenderer$vertices; }
    @Override public double unifiedRenderer$originX() { return lastMinX; }
    @Override public double unifiedRenderer$originZ() { return lastMinZ; }
}
