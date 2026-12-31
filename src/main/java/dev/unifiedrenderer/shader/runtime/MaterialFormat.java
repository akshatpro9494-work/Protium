package dev.unifiedrenderer.shader.runtime;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;

/** The convention a resource pack declares for its material maps in {@code optifine/texture.properties}; Iris knows one. */
public record MaterialFormat(String name, String version) {
    public static final String FILE = "optifine/texture.properties";
    private static final String LAB_PBR = "lab-pbr";

    /** Empty when the file names no format or an unknown one. */
    public static Optional<MaterialFormat> parse(Properties file) {
        String[] parts = file.getProperty("format", "").split("/");
        return parts.length > 0 && parts[0].equals(LAB_PBR) ? Optional.of(new MaterialFormat(LAB_PBR, parts.length > 1 ? parts[1] : null)) : Optional.empty();
    }

    /** The macros a pack sees. */
    public List<String> defines() {
        String define = "MC_TEXTURE_FORMAT_" + name.toUpperCase(Locale.ROOT).replace('-', '_');
        return version == null ? List.of(define) : List.of(define, define + '_' + version.replaceAll("[.-]", "_"));
    }
}
