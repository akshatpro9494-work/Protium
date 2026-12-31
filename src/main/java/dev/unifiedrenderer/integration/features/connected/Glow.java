package dev.unifiedrenderer.integration.features.connected;

import dev.unifiedrenderer.game.Models;
import com.mojang.blaze3d.platform.Transparency;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.IOException;
import java.util.Map;
import java.util.Properties;

/**
 * Textures with a second one of the same name and an ending, usually {@code _e}, that glows in the dark. The glowing face joins
 * the model when it is made, so blocks, items and everything else that uses the model have it and nothing is asked later.
 */
public final class Glow {
    /** On the textures of an atlas. */
    public interface Sprite {
        TextureAtlasSprite unifiedRenderer$glow();
        void unifiedRenderer$glow(TextureAtlasSprite glow);
        boolean unifiedRenderer$glows();
        void unifiedRenderer$glows(boolean glows);
    }

    static final String USUAL = "_e";
    private static volatile boolean any;

    private Glow() {}

    /** Whether some texture in use glows. */
    public static boolean any() { return any; }

    /** Whether the face is such a second one: always lit fully, without shade. */
    public static boolean glows(BakedQuad quad) {
        var material = quad.materialInfo();
        return material.lightEmission() == 15 && ((Sprite) material.sprite()).unifiedRenderer$glows();
    }

    static String ending(ResourceManager resources) {
        for (String space : new String[]{"minecraft", "continuity"}) {
            var file = resources.getResource(Identifier.fromNamespaceAndPath(space, "optifine/emissive.properties"));
            if (file.isEmpty()) continue;
            try (var reader = file.get().openAsReader()) {
                var text = new Properties();
                text.load(reader);
                String ending = text.getProperty("suffix.emissive", "").strip();
                if (!ending.isEmpty() && Identifier.isValidPath(ending)) return ending;
            } catch (IOException | IllegalArgumentException unreadable) {
                ConnectedTextures.LOGGER.warn("The file for glowing textures cannot be read: {}", unreadable.toString());
            }
        }
        return USUAL;
    }

    /** Pairs the textures of a new atlas, before models are made with them. */
    static void pair(Map<Identifier, TextureAtlasSprite> sprites, String ending) {
        for (var entry : sprites.entrySet()) {
            var name = entry.getKey();
            if (!name.getPath().endsWith(ending)) continue;
            var base = sprites.get(name.withPath(name.getPath().substring(0, name.getPath().length() - ending.length())));
            if (base == null) continue;
            ((Sprite) base).unifiedRenderer$glow(entry.getValue());
            ((Sprite) entry.getValue()).unifiedRenderer$glows(true);
            any = true;
        }
    }

    static void none() { any = false; }

    /** The glowing face for one of a model, or null. */
    public static BakedQuad over(BakedQuad quad) {
        var material = quad.materialInfo();
        var glow = ((Sprite) material.sprite()).unifiedRenderer$glow();
        if (glow == null) return null;
        var looks = material.layer() == ChunkSectionLayer.TRANSLUCENT ? Transparency.TRANSLUCENT : Transparency.TRANSPARENT;
        return Faces.with(quad, glow, Models.material(new Material.Baked(glow, false), looks, -1, Direction.UP, 15));
    }
}
