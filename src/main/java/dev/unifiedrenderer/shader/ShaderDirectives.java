package dev.unifiedrenderer.shader;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Bounded metadata extraction from one ACTIVE, PREPROCESSED source, with comments preserved.
 * No preprocessing, GLSL expression evaluation, cross-program merging, GPU format mapping or dispatch.
 * Constants must occupy one physical line. Standalone constant lines inside block comments are
 * intentionally recognized, as in Iris; line-comment examples and quoted text are never directives.
 * Reference: shaders.properties/current/reference/constants/ and installed Iris 1.11.7 parsers.
 */
public final class ShaderDirectives {
    public enum Severity { WARNING, ERROR }
    public enum TargetOrigin { NONE, DEFAULT_UNRESOLVED, DRAWBUFFERS, RENDERTARGETS, INVALID }
    public enum DispatchMode { NONE, FIXED, RENDER_RELATIVE, DEFAULT_RENDER_RELATIVE, INVALID }
    /** Pack format names only. These do not imply Vulkan format support or a chosen VkFormat. */
    public enum TextureFormat {
        RGBA, R8, RG8, RGB8, RGBA8, R8_SNORM, RG8_SNORM, RGB8_SNORM, RGBA8_SNORM,
        R16, RG16, RGB16, RGBA16, R16_SNORM, RG16_SNORM, RGB16_SNORM, RGBA16_SNORM,
        R16F, RG16F, RGB16F, RGBA16F, R32F, RG32F, RGB32F, RGBA32F,
        R8I, RG8I, RGB8I, RGBA8I, R8UI, RG8UI, RGB8UI, RGBA8UI,
        R16I, RG16I, RGB16I, RGBA16I, R16UI, RG16UI, RGB16UI, RGBA16UI,
        R32I, RG32I, RGB32I, RGBA32I, R32UI, RG32UI, RGB32UI, RGBA32UI,
        RGBA2, RGBA4, R3_G3_B2, RGB5_A1, RGB565, RGB10_A2, RGB10_A2UI, R11F_G11F_B10F, RGB9_E5
    }
    public record Diagnostic(Severity severity, String code, String resource, int line, String message) { }
    public record Int3(int x, int y, int z) { }
    public record Vec2(float x, float y) { }
    public record Vec4(float x, float y, float z, float w) { }
    /** Null fields mean unspecified in this source; no pack/global defaults are inferred. */
    public record BufferSettings(TextureFormat format, Boolean clear, Vec4 clearColor, Boolean mipmap) { }
    /**
     * Explicit dispatch declarations are retained independently; fixed groups take precedence.
     * Null localSize means not established. Omitted axes in a recognized layout default to one.
     * Hardware limits and indirect.pass properties require a later planning step.
     */
    public record ComputeSettings(Int3 workGroups, Vec2 workGroupsRender, Int3 localSize, DispatchMode dispatchMode) { }
    public record Result(String resource, ShaderPrograms.Stage stage, List<Integer> renderTargets,
                         TargetOrigin renderTargetOrigin, Map<String, BufferSettings> buffers,
                         ComputeSettings compute, List<Diagnostic> diagnostics) {
        public Result {
            renderTargets = List.copyOf(renderTargets);
            buffers = Collections.unmodifiableMap(new TreeMap<>(buffers));
            diagnostics = List.copyOf(diagnostics);
        }
        public boolean hasErrors() { return diagnostics.stream().anyMatch(d -> d.severity == Severity.ERROR); }
        public boolean explicitRenderTargets() {
            return renderTargetOrigin == TargetOrigin.DRAWBUFFERS || renderTargetOrigin == TargetOrigin.RENDERTARGETS;
        }
    }
    private record Item(int offset, int line, String text, boolean target) { }
    private record BufferField(String buffer, String field) { }
    private static final int MAX_CHARS = 32 << 20, MAX_LINE = 65_536, MAX_ITEMS = 20_000, MAX_DIAGNOSTICS = 4096;
    private static final Pattern CONST = Pattern.compile("^const\\h++([A-Za-z_][A-Za-z_0-9]*)\\h++([A-Za-z_][A-Za-z_0-9]*)\\h*+=\\h*+([^;]*);\\h*+$");
    private static final Pattern CONST_HEAD = Pattern.compile("^const\\h+\\S+\\h+([A-Za-z_][A-Za-z_0-9]*).*");
    private static final Pattern BUFFER = Pattern.compile("^(colortex([0-9]+)|shadowcolor([0-9]+)|shadowColor([0-9]+)|gcolor|gdepth|gnormal|composite|gaux[1-4]|shadowcolor)(Format|ClearColor|Clear|MipmapEnabled|Mipmap)$");
    private static final List<String> ALIASES = List.of("gcolor", "gdepth", "gnormal", "composite", "gaux1", "gaux2", "gaux3", "gaux4");
    private static final Pattern FLOAT = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fF]?");
    private static final Pattern INT = Pattern.compile("[+]?[0-9]+");
    private static final Pattern LAYOUT = Pattern.compile("^layout\\h*\\((.*)\\)\\h*in\\h*;\\h*$");
    private final String resource;
    private final ShaderPrograms.Stage stage;
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<String, Object> values = new HashMap<>();
    private final Map<String, Integer> lines = new HashMap<>();
    private List<Integer> targets = List.of();
    private TargetOrigin origin;
    private boolean invalidCompute;

    private ShaderDirectives(String resource, ShaderPrograms.Stage stage) {
        this.resource = resource; this.stage = stage;
        origin = stage == ShaderPrograms.Stage.FRAGMENT ? TargetOrigin.DEFAULT_UNRESOLVED : TargetOrigin.NONE;
    }

    public static Result parse(String resource, ShaderPrograms.Stage stage, String activePreprocessedSource) {
        Objects.requireNonNull(resource, "resource"); Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(activePreprocessedSource, "source");
        if (resource.isBlank() || resource.length() > 4096) throw new IllegalArgumentException("Invalid directive resource identity");
        if (activePreprocessedSource.length() > MAX_CHARS) throw new IllegalArgumentException("Directive source exceeds 32 Mi characters");
        var parser = new ShaderDirectives(resource, stage);
        parser.scan(activePreprocessedSource);
        return parser.finish();
    }

    private void scan(String source) {
        // Validate the original text before masking; otherwise a large or invalid comment
        // could avoid the same bounds imposed on executable text.
        int physicalLine = 1, physicalLength = 0;
        for (int i = 0; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (ch == '\0') { error("INVALID_TEXT", physicalLine, "NUL in directive input"); return; }
            if (ch == '\n' || ch == '\r') {
                if (ch == '\n' || i + 1 == source.length() || source.charAt(i + 1) != '\n') physicalLine++;
                physicalLength = 0;
            } else if (++physicalLength > MAX_LINE) {
                throw new IllegalArgumentException("Directive input physical line exceeds 65536 characters");
            }
        }
        char[] code = source.toCharArray();
        var items = new ArrayList<Item>();
        int line = 1;
        for (int i = 0; i < source.length();) {
            char ch = source.charAt(i);
            if (ch == '\n' || ch == '\r') {
                if (ch == '\n' || i + 1 == source.length() || source.charAt(i + 1) != '\n') line++;
                i++; continue;
            }
            if (ch == '"' || ch == '\'') {
                char quote = ch; int end = i + 1;
                while (end < source.length() && source.charAt(end) != '\n' && source.charAt(end) != '\r') {
                    if (source.charAt(end) == '\\' && end + 1 < source.length()
                            && source.charAt(end + 1) != '\n' && source.charAt(end + 1) != '\r') { end += 2; continue; }
                    if (source.charAt(end++) == quote) break;
                }
                // A marker prevents removing a leading string from turning following text into a directive.
                mask(code, i, end); code[i] = '?'; i = end; continue;
            }
            if (ch == '/' && i + 1 < source.length() && source.charAt(i + 1) == '/') {
                int end = i + 2;
                while (end < source.length() && source.charAt(end) != '\n' && source.charAt(end) != '\r') end++;
                mask(code, i, end); i = end; continue;
            }
            if (ch == '/' && i + 1 < source.length() && source.charAt(i + 1) == '*') {
                int end = source.indexOf("*/", i + 2);
                if (end < 0) { error("UNTERMINATED_COMMENT", line, "Unterminated block comment"); return; }
                String body = source.substring(i + 2, end);
                String trimmed = body.strip();
                if (trimmed.startsWith("DRAWBUFFERS") || trimmed.startsWith("RENDERTARGETS"))
                    add(items, new Item(i, line, trimmed, true));
                // Iris scans standalone physical const lines even inside block comments.
                collectLines(body, i + 2, line, true, items);
                for (int j = i; j < end + 2; j++) {
                    if (source.charAt(j) == '\n' || (source.charAt(j) == '\r' && (j + 1 == source.length() || source.charAt(j + 1) != '\n'))) line++;
                }
                mask(code, i, end + 2); i = end + 2; continue;
            }
            i++;
        }
        collectLines(new String(code), 0, 1, false, items);
        items.sort(Comparator.comparingInt(Item::offset));
        for (Item item : items) {
            if (item.target) target(item);
            else if (item.text.startsWith("layout")) localSize(item);
            else constant(item);
        }
    }

    private void collectLines(String text, int offset, int initialLine, boolean block, List<Item> items) {
        int start = 0, line = initialLine;
        while (start < text.length()) {
            int end = start;
            while (end < text.length() && text.charAt(end) != '\n' && text.charAt(end) != '\r') end++;
            if (end - start > MAX_LINE) throw new IllegalArgumentException("Directive input physical line exceeds 65536 characters");
            String raw = text.substring(start, end);
            int comment = raw.indexOf("//");
            String value = (comment < 0 ? raw : raw.substring(0, comment)).strip();
            if (!block && value.startsWith("#")) {
                String command = value.substring(1).stripLeading().split("\\s+", 2)[0];
                if (!Set.of("version", "line", "extension", "pragma").contains(command))
                    error("NOT_PREPROCESSED", line, "Input still contains #" + command + "; pass active preprocessed source");
            }
            if (value.startsWith("const ") || value.startsWith("const\t") || (!block && value.startsWith("layout"))) {
                if (block && start == 0) {
                    if (relevantConstant(value)) error("UNSUPPORTED_INLINE_COMMENT_CONST", line, "Block-comment constants must start on their own physical line");
                } else add(items, new Item(offset + start, line, value, false));
            }
            if (end < text.length() && text.charAt(end) == '\r') end++;
            if (end < text.length() && text.charAt(end) == '\n') end++;
            start = end; line++;
        }
    }

    private void target(Item item) {
        if (stage != ShaderPrograms.Stage.FRAGMENT) {
            warning("WRONG_STAGE", item.line, "Render target comments apply only to fragment programs"); return;
        }
        TargetOrigin next = item.text.startsWith("DRAWBUFFERS") ? TargetOrigin.DRAWBUFFERS : TargetOrigin.RENDERTARGETS;
        String prefix = next.name() + ":";
        try {
            if (!item.text.startsWith(prefix)) throw new IllegalArgumentException("Expected " + prefix);
            String body = item.text.substring(prefix.length()).trim();
            var parsed = new ArrayList<Integer>();
            if (next == TargetOrigin.DRAWBUFFERS) {
                if (body.length() > 32) throw new IllegalArgumentException("Target list exceeds 32 attachments");
                for (int i = 0; i < body.length(); i++) {
                    char digit = body.charAt(i);
                    if (digit < '0' || digit > '9') throw new IllegalArgumentException("DRAWBUFFERS requires ASCII digits without separators");
                    parsed.add(digit - '0');
                }
            } else {
                // Installed Iris splits at commas without trimming individual elements.
                if (body.isEmpty()) throw new IllegalArgumentException("RENDERTARGETS requires comma-separated indices");
                for (String value : body.split(",", 33)) {
                    if (parsed.size() == 32) throw new IllegalArgumentException("Target list exceeds 32 attachments");
                    parsed.add(nonnegativeInteger(value));
                }
            }
            if (parsed.size() > 32 || parsed.stream().anyMatch(n -> n > 31)) throw new IllegalArgumentException("Color attachment indices and list length are limited to 32");
            if (new HashSet<>(parsed).size() != parsed.size()) throw new IllegalArgumentException("Duplicate render target attachment");
            if ((origin == TargetOrigin.DRAWBUFFERS || origin == TargetOrigin.RENDERTARGETS) && !targets.equals(parsed))
                warning("REPLACED_TARGETS", item.line, "Later target comment replaces earlier mapping in source order");
            targets = List.copyOf(parsed); origin = next;
        } catch (IllegalArgumentException invalid) {
            targets = List.of(); origin = TargetOrigin.INVALID;
            error("INVALID_TARGETS", item.line, invalid.getMessage());
        }
    }

    private void constant(Item item) {
        var head = CONST_HEAD.matcher(item.text);
        if (!head.matches()) return;
        String name = head.group(1);
        if (!relevant(name)) return;
        var declaration = CONST.matcher(item.text);
        if (!declaration.matches()) {
            if (name.equals("workGroups") || name.equals("workGroupsRender")) invalidCompute = true;
            error("UNSUPPORTED_DECLARATION", item.line, "Expected a single-line const declaration for " + name);
            return;
        }
        String type = declaration.group(1), value = declaration.group(3).strip();
        try {
            if (name.equals("workGroups") || name.equals("workGroupsRender")) {
                if (stage != ShaderPrograms.Stage.COMPUTE) { warning("WRONG_STAGE", item.line, name + " applies only to compute programs"); return; }
                if (name.equals("workGroups")) {
                    requireType(type, "ivec3"); String[] components = vector(value, "ivec3", 3);
                    put(name, new Int3(nonnegativeInteger(components[0]), nonnegativeInteger(components[1]), nonnegativeInteger(components[2])), item.line);
                } else {
                    requireType(type, "vec2"); String[] components = vector(value, "vec2", 2);
                    float x = finiteFloat(components[0]), y = finiteFloat(components[1]);
                    if (x < 0 || y < 0) throw new IllegalArgumentException("Relative group scales cannot be negative");
                    put(name, new Vec2(x, y), item.line);
                }
                return;
            }
            if (name.equals("generateShadowColorMipmap")) {
                requireType(type, "bool"); boolean enabled = booleanValue(value);
                for (int i = 0; i < 8; i++) put("shadowcolor" + i + ".mipmap", enabled, item.line);
                return;
            }
            BufferField field = bufferField(name);
            switch (field.field) {
                case "Format" -> { requireType(type, "int"); put(field.buffer + ".format", TextureFormat.valueOf(value), item.line); }
                case "Clear" -> { requireType(type, "bool"); put(field.buffer + ".clear", booleanValue(value), item.line); }
                case "ClearColor" -> {
                    requireType(type, "vec4"); String[] components = vector(value, "vec4", 4);
                    put(field.buffer + ".clearColor", new Vec4(finiteFloat(components[0]), finiteFloat(components[1]), finiteFloat(components[2]), finiteFloat(components[3])), item.line);
                }
                case "Mipmap", "MipmapEnabled" -> {
                    requireType(type, "bool");
                    if (field.buffer.startsWith("colortex") && stage != ShaderPrograms.Stage.FRAGMENT) {
                        warning("WRONG_STAGE", item.line, "Colortex mipmap requests are per fragment program"); return;
                    }
                    put(field.buffer + ".mipmap", booleanValue(value), item.line);
                }
                default -> throw new IllegalArgumentException("Unsupported buffer field");
            }
        } catch (IllegalArgumentException invalid) {
            if (name.equals("workGroups") || name.equals("workGroupsRender")) invalidCompute = true;
            error("INVALID_DIRECTIVE", item.line, name + ": " + invalid.getMessage());
        }
    }

    private void localSize(Item item) {
        if (!item.text.contains("local_size")) return;
        if (stage != ShaderPrograms.Stage.COMPUTE) { warning("WRONG_STAGE", item.line, "Local workgroup sizes apply only to compute programs"); return; }
        try {
            var layout = LAYOUT.matcher(item.text);
            if (!layout.matches()) throw new IllegalArgumentException("Only a single-line layout(local_size_*=integer, ...) in; is supported");
            int[] dimensions = {1, 1, 1}; boolean[] present = new boolean[3];
            for (String part : layout.group(1).split(",", -1)) {
                String[] pair = part.trim().split("\\s*=\\s*", -1);
                if (pair.length != 2 || !Set.of("local_size_x", "local_size_y", "local_size_z").contains(pair[0]))
                    throw new IllegalArgumentException("Unsupported local-size qualifier; specialization/expression layouts are not evaluated");
                int axis = pair[0].charAt(pair[0].length() - 1) - 'x';
                if (present[axis]) throw new IllegalArgumentException("Repeated local-size axis");
                String literal = pair[1].replaceFirst("[uU]$", "");
                String unsigned = literal.startsWith("+") ? literal.substring(1) : literal;
                if (unsigned.startsWith("0") && unsigned.length() > 1)
                    throw new IllegalArgumentException("Only decimal local-size literals without leading zeros are supported");
                dimensions[axis] = nonnegativeInteger(literal);
                if (dimensions[axis] == 0) throw new IllegalArgumentException("Local workgroup size must be positive");
                present[axis] = true;
            }
            put("localSize", new Int3(dimensions[0], dimensions[1], dimensions[2]), item.line);
        } catch (IllegalArgumentException invalid) {
            invalidCompute = true;
            error("INVALID_LOCAL_SIZE", item.line, invalid.getMessage());
        }
    }

    private Result finish() {
        var buffers = new TreeMap<String, BufferSettings>();
        var names = new TreeSet<String>();
        for (String key : values.keySet()) if (key.contains(".")) names.add(key.substring(0, key.indexOf('.')));
        for (String name : names) buffers.put(name, new BufferSettings((TextureFormat) values.get(name + ".format"),
                (Boolean) values.get(name + ".clear"), (Vec4) values.get(name + ".clearColor"), (Boolean) values.get(name + ".mipmap")));
        Int3 fixed = (Int3) values.get("workGroups"), local = (Int3) values.get("localSize");
        Vec2 relative = (Vec2) values.get("workGroupsRender");
        DispatchMode mode = stage != ShaderPrograms.Stage.COMPUTE ? DispatchMode.NONE : invalidCompute ? DispatchMode.INVALID
                : fixed != null ? DispatchMode.FIXED : relative != null ? DispatchMode.RENDER_RELATIVE : DispatchMode.DEFAULT_RENDER_RELATIVE;
        if (fixed != null && relative != null) warning("FIXED_GROUPS_PRECEDENCE", lines.get("workGroups"), "workGroups takes precedence; workGroupsRender is retained but not selected");
        return new Result(resource, stage, targets, origin, buffers, new ComputeSettings(fixed, relative, local, mode), diagnostics);
    }

    private void put(String key, Object value, int line) {
        Object old = values.put(key, value);
        if (old != null && !old.equals(value)) warning("REPLACED_DIRECTIVE", line, key + " replaces a different declaration at line " + lines.get(key));
        lines.put(key, line);
    }

    private static BufferField bufferField(String name) {
        var match = BUFFER.matcher(name);
        if (!match.matches()) throw new IllegalArgumentException("Unsupported buffer name");
        String base = match.group(1), field = match.group(5);
        int alias = ALIASES.indexOf(base);
        boolean shadow = base.startsWith("shadow");
        if (base.equals("shadowcolor")) throw new IllegalArgumentException("Shadow color constant names require an explicit buffer index");
        if (base.startsWith("shadowColor") && !field.equals("Mipmap")) throw new IllegalArgumentException("shadowColor alias is supported only for Mipmap");
        if ((shadow && field.equals("MipmapEnabled")) || (!shadow && field.equals("Mipmap"))) throw new IllegalArgumentException("Wrong mipmap directive suffix for buffer family");
        String digits = alias >= 0 ? Integer.toString(alias) : base.substring(shadow ? "shadowcolor".length() : "colortex".length());
        int index = nonnegativeInteger(digits);
        if (!digits.equals(Integer.toString(index))) throw new IllegalArgumentException("Buffer names require canonical indices without leading zeros");
        if (index >= (shadow ? 8 : 32)) throw new IllegalArgumentException("Buffer index outside supported pack range");
        return new BufferField((shadow ? "shadowcolor" : "colortex") + index, field);
    }

    private static String[] vector(String value, String constructor, int size) {
        String prefix = constructor + "(";
        String compact = value.replaceFirst("^" + constructor + "\\h+\\(", prefix);
        if (!compact.startsWith(prefix) || !compact.endsWith(")")) throw new IllegalArgumentException("Expected " + constructor + " constructor");
        String[] components = compact.substring(prefix.length(), compact.length() - 1).split(",", -1);
        if (components.length != size) throw new IllegalArgumentException("Expected exactly " + size + " literal components; splats and expressions are unsupported");
        for (int i = 0; i < components.length; i++) components[i] = components[i].trim();
        return components;
    }
    private static int nonnegativeInteger(String value) {
        if (!INT.matcher(value).matches()) throw new IllegalArgumentException("Expected a nonnegative decimal integer literal");
        return Integer.parseInt(value);
    }
    private static float finiteFloat(String value) {
        if (!FLOAT.matcher(value).matches()) throw new IllegalArgumentException("Expected a decimal float literal");
        float parsed = Float.parseFloat(value);
        if (!Float.isFinite(parsed)) throw new IllegalArgumentException("Nonfinite float value");
        return parsed;
    }
    private static boolean booleanValue(String value) {
        if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException("Expected true or false literal");
        return value.equals("true");
    }
    private static void requireType(String actual, String required) {
        if (!actual.equals(required)) throw new IllegalArgumentException("Expected const " + required + ", found " + actual);
    }
    private static boolean relevant(String name) {
        return BUFFER.matcher(name).matches() || name.equals("workGroups") || name.equals("workGroupsRender") || name.equals("generateShadowColorMipmap");
    }
    private static boolean relevantConstant(String line) {
        var head = CONST_HEAD.matcher(line); return head.matches() && relevant(head.group(1));
    }
    private static void mask(char[] text, int from, int to) {
        for (int i = from; i < to; i++) if (text[i] != '\r' && text[i] != '\n') text[i] = ' ';
    }
    private static void add(List<Item> items, Item item) {
        if (items.size() >= MAX_ITEMS) throw new IllegalArgumentException("Directive input exceeds 20000 candidate declarations");
        items.add(item);
    }
    private void warning(String code, int line, String message) { diagnostic(Severity.WARNING, code, line, message); }
    private void error(String code, int line, String message) { diagnostic(Severity.ERROR, code, line, message); }
    private void diagnostic(Severity severity, String code, int line, String message) {
        if (diagnostics.size() >= MAX_DIAGNOSTICS) throw new IllegalArgumentException("Directive diagnostics exceed 4096 entries");
        diagnostics.add(new Diagnostic(severity, code, resource, line, message));
    }
}
