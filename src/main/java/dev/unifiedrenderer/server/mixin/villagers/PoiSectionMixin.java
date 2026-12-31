package dev.unifiedrenderer.server.mixin.villagers;

import dev.unifiedrenderer.server.PlaceWalk;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;
import java.util.Set;

@Mixin(value = PoiSection.class, remap = false)
abstract class PoiSectionMixin implements PlaceWalk.Section {
    @Shadow @Final private Map<Holder<PoiType>, Set<PoiRecord>> byType;

    @Override public Map<Holder<PoiType>, Set<PoiRecord>> unifiedRenderer$byType() { return byType; }
}
