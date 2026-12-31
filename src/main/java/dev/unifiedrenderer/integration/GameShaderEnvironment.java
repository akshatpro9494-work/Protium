package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.integration.features.connected.ConnectedTextures;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.runtime.MaterialFormat;
import dev.unifiedrenderer.shader.runtime.PackDimension;
import dev.unifiedrenderer.shader.runtime.ShaderEnvironment;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biomes;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Reads the {@link ShaderEnvironment} inputs of the running game. */
public final class GameShaderEnvironment {
    private GameShaderEnvironment() {}

    /** What a pack is told about another mod being there, as far as this renderer works with that mod. */
    private static final Map<String, String> MODS = Map.of("continuity", "IRIS_HAS_CONNECTED_TEXTURES");

    public static SavedShaderOptions read(Path packPath, PackDimension dimension) throws IOException {
        var defines = new ArrayList<>(MaterialTextures.format(Minecraft.getInstance().getResourceManager()).map(MaterialFormat::defines).orElse(List.of()));
        MODS.forEach((mod, define) -> { if (FabricLoader.getInstance().isModLoaded(mod)) defines.add(define); });
        if (ConnectedTextures.glassConnects()) defines.add("IRIS_HAS_CONNECTED_TEXTURES");
        var host = new ShaderEnvironment.Host(SharedConstants.getCurrentVersion().name(),
                Minecraft.getInstance().options.mipmapLevels().get(), RenderSystem.getDevice().getDeviceInfo().vendorName(),
                System.getProperty("os.name"), biomes(), dimension, defines);
        try (var pack = ShaderPack.open(packPath)) {
            return ShaderEnvironment.of(pack, host);
        }
    }

    /** Biome paths in the order {@link Biomes} registers them, which is the order of its constants. */
    static List<String> biomes() {
        var names = new ArrayList<String>();
        try {
            for (var field : Biomes.class.getDeclaredFields())
                if (Modifier.isStatic(field.getModifiers()) && field.getType() == ResourceKey.class)
                    names.add(((ResourceKey<?>) field.get(null)).identifier().getPath());
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Biome constants are not readable", failure);
        }
        return names;
    }
}
