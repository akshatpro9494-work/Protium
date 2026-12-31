package dev.unifiedrenderer.integration;

import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import dev.unifiedrenderer.shader.ShaderPack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

/** The pack's own pictures, read together with its programs in the background: checking and unpacking them takes longer than a frame. */
record PackPictures(String contentHash, Map<String, Picture> pictures) {
    /** @param pixels red in the lowest byte, row after row */
    record Picture(int width, int height, int[] pixels, boolean blur, boolean clamp) {}

    /** @param textures the pack's texture names with their places, of which only its own files are read */
    static PackPictures read(Path packPath, Map<String, String> textures) throws IOException {
        var pictures = new HashMap<String, Picture>();
        try (var pack = ShaderPack.open(packPath)) {
            for (String path : new TreeSet<>(textures.values()))
                if (path.endsWith(".png") && path.indexOf(':') < 0) pictures.put(path, read(pack, path));
            return new PackPictures(pack.contentHash(), Map.copyOf(pictures));
        }
    }

    private static Picture read(ShaderPack pack, String path) throws IOException {
        boolean blur = false, clamp = false;
        if (pack.contains(path + ".mcmeta")) {
            var meta = JsonParser.parseString(new String(pack.read(path + ".mcmeta"), StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonObject("texture");
            blur = meta != null && meta.has("blur") && meta.get("blur").getAsBoolean();
            clamp = meta != null && meta.has("clamp") && meta.get("clamp").getAsBoolean();
        }
        try (var image = NativeImage.read(pack.read(path))) {
            return new Picture(image.getWidth(), image.getHeight(), image.getPixelsABGR(), blur, clamp);
        }
    }
}
