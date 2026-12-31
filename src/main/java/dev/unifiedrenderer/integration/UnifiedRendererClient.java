package dev.unifiedrenderer.integration;

import net.fabricmc.api.ClientModInitializer;

/** Most of the mod works through its hooks into the game and needs nothing at the start. */
public final class UnifiedRendererClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        HeapTarget.install();
    }
}
