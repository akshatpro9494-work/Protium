package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.compiler.ShaderResourceUsage;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;

/** Reads and compiles the selected End prepare pair from the external pack with its saved options. */
public final class PackPrepareProgram {
    public static final String PROGRAM = "world1/prepare";
    public static final String IMAGE = "endcrystal_img";
    public static final Set<String> REFERENCE_FEATURES = Set.of(
            "CUSTOM_IMAGES", "SSBO", "BLOCK_EMISSION_ATTRIBUTE", "FADE_VARIABLE", "ENTITY_TRANSLUCENT");

    public record Stage(String resource, String preprocessedSha256, String translatedSha256,
                        VulkanShaderCompiler.Module module, ShaderResourceUsage.Analysis usage) {}
    private PackPrepareProgram() {}

    public static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
