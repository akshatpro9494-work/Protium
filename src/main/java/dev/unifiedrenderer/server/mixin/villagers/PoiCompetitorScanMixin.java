package dev.unifiedrenderer.server.mixin.villagers;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.PoiCompetitorScan;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.stream.Stream;

/** Every tick each villager with a workplace looks for others with the same one, among all it sees. */
@Mixin(value = PoiCompetitorScan.class, remap = false)
abstract class PoiCompetitorScanMixin {
    @Shadow private static Villager selectWinner(Villager first, Villager second) { throw new AssertionError(); }
    @Shadow private static boolean competesForSameJobsite(GlobalPos place, Holder<PoiType> kind, Villager other) { throw new AssertionError(); }

    /** Does the search and leaves the game an empty stream. */
    @WrapOperation(method = "lambda$create$3", at = @At(value = "INVOKE", target = "Ljava/util/List;stream()Ljava/util/stream/Stream;"))
    private static Stream<LivingEntity> unifiedRenderer$compete(List<LivingEntity> near, Operation<Stream<LivingEntity>> unused, BehaviorBuilder.Instance<?> instance, MemoryAccessor<?, ?> memory, Villager body, GlobalPos place, Holder<PoiType> kind) {
        var winner = body;
        for (var creature : near) if (creature != body && creature instanceof Villager other && other.isAlive() && competesForSameJobsite(place, kind, other)) winner = selectWinner(winner, other);
        return Stream.empty();
    }
}
