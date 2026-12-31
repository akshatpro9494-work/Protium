package dev.unifiedrenderer.integration.mixin.features;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.serialization.Codec;
import dev.unifiedrenderer.integration.far.FarDistance;
import dev.unifiedrenderer.integration.far.FarSimulation;
import dev.unifiedrenderer.integration.far.FarTerrain;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.settings.Setting;
import net.minecraft.client.Camera;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Lets one choose larger distances, while the game itself goes on with what it can do. */
@Mixin(value = Options.class, remap = false)
abstract class FarMixin {
    @Shadow @Final private OptionInstance<Integer> renderDistance;
    @Shadow @Final private OptionInstance<Integer> simulationDistance;

    @ModifyExpressionValue(method = "<init>", at = @At(value = "CONSTANT", args = "intValue=32"),
            slice = @Slice(from = @At(value = "CONSTANT", args = "stringValue=options.renderDistance"), to = @At(value = "CONSTANT", args = "stringValue=options.simulationDistance")))
    private int unifiedRenderer$render(int most) { return Features.ACTIVE ? FarDistance.MOST : most; }

    @ModifyExpressionValue(method = "<init>", at = @At(value = "CONSTANT", args = "intValue=32"),
            slice = @Slice(from = @At(value = "CONSTANT", args = "stringValue=options.simulationDistance"), to = @At(value = "FIELD", target = "Lnet/minecraft/client/Options;simulationDistance:Lnet/minecraft/client/OptionInstance;")))
    private int unifiedRenderer$simulation(int most) { return Features.ACTIVE ? FarDistance.MOST_SIMULATED : most; }

    /** Right after both are made, and before the game reads its file. */
    @Inject(method = "<init>", at = @At(value = "FIELD", target = "Lnet/minecraft/client/Options;simulationDistance:Lnet/minecraft/client/OptionInstance;", shift = At.Shift.AFTER))
    private void unifiedRenderer$file(CallbackInfo callback) {
        if (!Features.ACTIVE) return;
        unifiedRenderer$keep(renderDistance, Setting.RENDER_DISTANCE, "Above 32 chunks in worlds on this computer only. Distant terrain in the settings of Protium says how it is drawn.");
        unifiedRenderer$keep(simulationDistance, Setting.SIMULATION_DISTANCE, "How far creatures, plants and machines go on. Above 32 chunks in worlds on this computer only, and it is a lot of work for the processor and its memory, not for the graphics card.");
    }

    @Unique @SuppressWarnings("unchecked") private static void unifiedRenderer$keep(OptionInstance<Integer> option, Setting setting, String explanation) {
        var access = (OptionAccess<Integer>) (Object) option;
        access.unifiedRenderer$codec(Codec.intRange(2, FarDistance.GAME + 1).xmap(value -> FarDistance.read(setting, value), value -> FarDistance.write(setting, value)));
        access.unifiedRenderer$tooltip(OptionInstance.cachedConstantTooltip(Component.literal(explanation)));
    }

    @ModifyReturnValue(method = "getEffectiveRenderDistance", at = @At("RETURN"))
    private int unifiedRenderer$loaded(int distance) { return Features.ACTIVE ? Math.min(distance, FarDistance.near()) : distance; }

    /** The server is told what the game can load. */
    @ModifyExpressionValue(method = "buildPlayerInformation", at = @At(value = "INVOKE", target = "Ljava/lang/Integer;intValue()I", ordinal = 0))
    private int unifiedRenderer$asked(int distance) { return Math.min(distance, FarDistance.GAME); }

    @Mixin(value = IntegratedServer.class, remap = false)
    abstract static class Server {
        /** Goes with its server. */
        @Unique private final FarSimulation unifiedRenderer$simulation = new FarSimulation();

        @ModifyExpressionValue(method = "tickServer", at = @At(value = "INVOKE", target = "Ljava/lang/Integer;intValue()I", ordinal = 0))
        private int unifiedRenderer$loaded(int distance) { return Features.ACTIVE ? FarDistance.near() : distance; }

        @Inject(method = "tickServer", at = @At("TAIL"))
        private void unifiedRenderer$simulated(CallbackInfo callback) { if (Features.ACTIVE) unifiedRenderer$simulation.tick((IntegratedServer) (Object) this); }
    }

    @Mixin(value = Camera.class, remap = false)
    abstract static class View {
        @ModifyExpressionValue(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Options;getEffectiveRenderDistance()I"))
        private int unifiedRenderer$depth(int distance) { return FarTerrain.depth(distance); }
    }

    @Mixin(value = net.minecraft.client.Options.class, remap = false)
    abstract static class Renderer {
        @ModifyExpressionValue(method = "extractRenderState", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Options;getEffectiveRenderDistance()I"))
        private int unifiedRenderer$shown(int distance) { return FarTerrain.depth(distance); }
    }

    @Mixin(value = ClientLevel.class, remap = false)
    abstract static class Dropped {
        @Inject(method = "unload", at = @At("HEAD"))
        private void unifiedRenderer$dropped(LevelChunk chunk, CallbackInfo callback) { FarTerrain.unloaded(chunk.getPos().x(), chunk.getPos().z()); }
    }

    @Mixin(value = LevelChunk.class, remap = false)
    abstract static class Changed {
        @Shadow @Final private Level level;

        @Inject(method = "setBlockState", at = @At("RETURN"))
        private void unifiedRenderer$changed(BlockPos at, BlockState state, int flags, CallbackInfoReturnable<BlockState> callback) {
            if (callback.getReturnValue() != null) FarTerrain.changed(level, at);
        }
    }
}
