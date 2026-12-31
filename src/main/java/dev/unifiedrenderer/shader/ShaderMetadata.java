package dev.unifiedrenderer.shader;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Textual metadata inventory, deliberately distinct from evaluated pack configuration. */
public record ShaderMetadata(Map<String, String> textualProperties, List<String> duplicateKeys,
                             boolean hasPreprocessorDirectives, List<String> warnings) {
    private static final Pattern PREPROCESSOR = Pattern.compile("(?m)^\\h*#\\h*(?:if|ifdef|ifndef|elif|else|endif|define|undef|include)\\b");

    public ShaderMetadata {
        textualProperties = Collections.unmodifiableMap(new LinkedHashMap<>(textualProperties));
        duplicateKeys = List.copyOf(duplicateKeys);
        warnings = List.copyOf(warnings);
    }

    public static ShaderMetadata read(ShaderPack pack) throws IOException { return read(pack, "shaders.properties"); }

    public static ShaderMetadata read(ShaderPack pack, String resource) throws IOException {
        if (!pack.contains(resource)) return new ShaderMetadata(Map.of(), List.of(), false, List.of(resource + " is absent"));
        byte[] bytes = pack.read(resource);
        List<String> duplicates = new ArrayList<>();
        Map<String, String> values = new LinkedHashMap<>();
        Properties properties = new Properties() {
            @Override public synchronized Object put(Object key, Object value) {
                if (containsKey(key)) duplicates.add(key.toString());
                values.put(key.toString(), value.toString());
                return super.put(key, value);
            }
        };
        try {
            // Java .properties byte syntax: ISO-8859-1 with Unicode escapes and logical-line continuations.
            properties.load(new ByteArrayInputStream(bytes));
        } catch (IllegalArgumentException error) {
            throw new ShaderPackException(ShaderPackException.Code.INVALID_PROPERTIES,
                    "Malformed Java properties in " + resource + ": " + error.getMessage(), error);
        }
        boolean conditional = PREPROCESSOR.matcher(new String(bytes, StandardCharsets.ISO_8859_1)).find();
        List<String> warnings = new ArrayList<>();
        if (conditional) warnings.add("Preprocessor directives exist: textual values are NOT an effective configuration; conditions/macros are not evaluated");
        if (!duplicates.isEmpty()) warnings.add("Duplicate textual keys use Java Properties last-occurrence semantics; see duplicateKeys");
        return new ShaderMetadata(values, duplicates, conditional, warnings);
    }
}
