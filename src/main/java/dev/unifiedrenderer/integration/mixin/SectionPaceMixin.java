package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.unifiedrenderer.integration.SectionPace;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** See {@link SectionPace}. */
@Mixin(value = SectionRenderDispatcher.class, remap = false)
abstract class SectionPaceMixin implements SectionPace.Queue {
    @Shadow private volatile boolean closed;
    @Shadow public abstract int getCompileQueueSize();
    @Shadow public abstract int getFreeBufferCount();
    @Unique private final SectionPace unifiedRenderer$pace = new SectionPace();

    @Override public int unifiedRenderer$waiting() { return getCompileQueueSize(); }
    /** Without a free buffer the game puts the section back, and the worker that has one goes on. */
    @Override public boolean unifiedRenderer$ready() { return !closed && getFreeBufferCount() > 0; }

    @WrapMethod(method = "runTask")
    private void unifiedRenderer$inTurn(Operation<Void> original) {
        if (SectionPace.ACTIVE) unifiedRenderer$pace.run(this, () -> original.call());
        else original.call();
    }
}
