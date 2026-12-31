package dev.unifiedrenderer.shader.options;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Read-only Java-properties option snapshot. Unknown keys and original bytes are retained. */
public final class SavedShaderOptions {
    private static final int MAX_BYTES = 4 << 20;
    private final byte[] originalBytes;
    private final Map<String, String> values;
    private final List<String> duplicateKeys;

    private SavedShaderOptions(byte[] original, Map<String, String> values, List<String> duplicates) {
        originalBytes = original.clone();
        this.values = Collections.unmodifiableMap(new TreeMap<>(values));
        duplicateKeys = List.copyOf(duplicates);
    }
    public byte[] originalBytes() { return originalBytes.clone(); }
    public Map<String, String> values() { return values; }
    public List<String> duplicateKeys() { return duplicateKeys; }
    public List<String> diagnostics() {
        return duplicateKeys.isEmpty() ? List.of() : List.of("Repeated saved keys use the final Java Properties value; original bytes retain every entry: " + duplicateKeys);
    }

    public static SavedShaderOptions read(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        if (Files.size(path) > MAX_BYTES) throw new IOException("Saved shader options exceed 4 MiB");
        try (var input = Files.newInputStream(path)) { return parse(input.readNBytes(MAX_BYTES + 1)); }
    }

    /** A snapshot of values made in process; its bytes are the sorted {@code name=value} lines. */
    public static SavedShaderOptions of(Map<String, String> values) {
        var sorted = new TreeMap<>(values);
        var text = new StringBuilder();
        sorted.forEach((name, value) -> text.append(name).append('=').append(value).append('\n'));
        return new SavedShaderOptions(text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), sorted, List.of());
    }

    /** A snapshot in the syntax of a saved .txt file, so that {@link #parse} gives the same values. The same values make the same bytes. */
    public static SavedShaderOptions properties(Map<String, String> values) {
        var properties = new Properties();
        properties.putAll(values);
        var bytes = new java.io.ByteArrayOutputStream();
        try { properties.store(bytes, null); }
        catch (IOException impossible) { throw new java.io.UncheckedIOException(impossible); }
        // The only comment is the date, by which compiled shaders would never be found again.
        var text = bytes.toString(java.nio.charset.StandardCharsets.ISO_8859_1).replaceFirst("^#[^\\n]*\\n", "");
        return new SavedShaderOptions(text.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), values, List.of());
    }

    /** Byte syntax is ISO-8859-1 plus Java properties escapes, matching saved .txt settings. */
    public static SavedShaderOptions parse(byte[] original) throws IOException {
        Objects.requireNonNull(original, "original");
        if (original.length > MAX_BYTES) throw new IOException("Saved shader options exceed 4 MiB");
        byte[] snapshot = original.clone();
        var duplicates = new ArrayList<String>();
        var properties = new Properties() {
            @Override public synchronized Object put(Object key, Object value) {
                if (containsKey(key)) duplicates.add(key.toString());
                return super.put(key, value);
            }
        };
        try { properties.load(new ByteArrayInputStream(snapshot)); }
        catch (IllegalArgumentException invalid) { throw new IOException("Malformed saved shader option properties: " + invalid.getMessage(), invalid); }
        var values = new TreeMap<String, String>();
        for (String name : properties.stringPropertyNames()) values.put(name, properties.getProperty(name));
        return new SavedShaderOptions(snapshot, values, duplicates);
    }
}
