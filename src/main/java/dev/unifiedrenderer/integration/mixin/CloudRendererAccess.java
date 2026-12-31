package dev.unifiedrenderer.integration.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** The game's cloud faces, three bytes each. The pack draws its clouds from the same buffer. Null until the game has loaded and built them. */
@Mixin(value = CloudRenderer.class, remap = false)
public interface CloudRendererAccess {
    @Accessor("texture") CloudRenderer.TextureData unifiedRenderer$cells();
    @Accessor("utb") MappableRingBuffer unifiedRenderer$faces();
    @Accessor("quadCount") int unifiedRenderer$faceCount();

    @Mixin(value = CloudRenderer.class, remap = false)
    abstract class Faces {
        /** The game reads the buffer as texels; an instanced draw reads it as vertices. */
        @ModifyArg(method = "prepare(ILnet/minecraft/client/CloudStatus;FILnet/minecraft/world/phys/Vec3;JF)V", index = 1, require = 1,
                at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/MappableRingBuffer;<init>(Ljava/util/function/Supplier;II)V"))
        private int unifiedRenderer$drawable(int usage) {
            return RenderMode.CURRENT.rendersNatively() ? usage | GpuBuffer.USAGE_VERTEX : usage;
        }
    }
}
