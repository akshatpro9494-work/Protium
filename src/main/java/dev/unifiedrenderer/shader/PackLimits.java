package dev.unifiedrenderer.shader;

/** Bounds apply before allocation/decompression and again to bytes actually read. */
public record PackLimits(int maxEntries, long maxArchiveBytes, long maxEntryBytes,
                         long maxTotalBytes, int maxCompressionRatio, int maxIncludeDepth,
                         int maxIncludeVisits, int maxExpandedCharacters, int maxExpandedLines) {
    public static PackLimits defaults() {
        return new PackLimits(50_000, 512L << 20, 32L << 20, 512L << 20,
                200, 64, 8_192, 16 << 20, 250_000);
    }

    public PackLimits {
        if (maxEntries < 1 || maxArchiveBytes < 1 || maxEntryBytes < 1
                || maxEntryBytes > Integer.MAX_VALUE - 8 || maxTotalBytes < maxEntryBytes
                || maxCompressionRatio < 1 || maxIncludeDepth < 1 || maxIncludeDepth > 256
                || maxIncludeVisits < 1 || maxExpandedCharacters < 1 || maxExpandedLines < 1) {
            throw new IllegalArgumentException("Invalid shader-pack limits");
        }
    }
}
