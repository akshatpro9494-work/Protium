package dev.unifiedrenderer.server.mixin.chunks;

import dev.unifiedrenderer.server.StoredData;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SavedDataStorage.class, remap = false)
abstract class SavedDataStorageMixin implements StoredData {
    @Unique private int unifiedRenderer$puts;

    @Override public int unifiedRenderer$puts() { return unifiedRenderer$puts; }

    @Inject(method = "set", at = @At("HEAD"))
    private void unifiedRenderer$put(SavedDataType<?> type, SavedData data, CallbackInfo info) { unifiedRenderer$puts++; }
}
