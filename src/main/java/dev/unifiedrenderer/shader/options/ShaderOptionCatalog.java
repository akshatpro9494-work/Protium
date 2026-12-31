package dev.unifiedrenderer.shader.options;

import dev.unifiedrenderer.shader.ShaderPack;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Immutable, bounded option discovery and source edits; no preprocessing or shader execution. */
public final class ShaderOptionCatalog {
    public enum Kind { BOOLEAN_DEFINE, VALUE_DEFINE, BOOLEAN_CONST, VALUE_CONST }
    public enum Severity { WARNING, ERROR }
    public record Diagnostic(Severity severity, String code, String resource, int line, String message) { }
    public record Location(String resource, int line) { }
    public record Option(String name, Kind kind, String defaultValue, List<String> allowedValues,
                         String description, List<Location> locations) {
        public Option { allowedValues = List.copyOf(allowedValues); locations = List.copyOf(locations); }
    }
    public record AppliedOptions(Map<String, String> sources, Map<String, String> appliedOverrides,
                                 Map<String, String> preservedOverrides, List<Diagnostic> diagnostics) {
        public AppliedOptions {
            sources = immutable(sources); appliedOverrides = immutable(appliedOverrides);
            preservedOverrides = immutable(preservedOverrides); diagnostics = List.copyOf(diagnostics);
        }
        public boolean hasErrors() { return diagnostics.stream().anyMatch(d -> d.severity == Severity.ERROR); }
    }
    private record Declaration(String name, Kind kind, String type, String defaultValue,
                               List<String> values, String description, Location location,
                               int editStart, int editEnd) { }
    private record Edit(int start, int end, String replacement) { }
    private record ParsedFile(List<Declaration> declarations, Set<String> references, Set<String> includes) { }
    private record CommentState(boolean inBlock, String visible) { }

    private static final int MAX_SOURCES = 8192, MAX_OPTIONS = 20_000, MAX_DECLARATIONS = 100_000;
    private static final long MAX_CHARACTERS = 64L << 20;
    private static final String IDENTIFIER = "[A-Za-z_][A-Za-z_0-9]*";
    private static final String TOKEN = "(?:" + IDENTIFIER + "|[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fFuU]?)";
    private static final Pattern DEFINE = Pattern.compile("^(\\h*)(?:(//)\\h*)?#define\\h+(" + IDENTIFIER + ")(.*)$");
    private static final Pattern VALUE_TAIL = Pattern.compile("^(\\h+)(" + TOKEN + ")(\\h*)(?://(.*))?$");
    private static final Pattern BOOLEAN_TAIL = Pattern.compile("^\\h*(?://(.*))?$");
    private static final Pattern CONSTANT = Pattern.compile("^\\h*const\\h+(bool|int|float)\\h+(" + IDENTIFIER
            + ")\\h*=\\h*(" + TOKEN + ")\\h*;\\h*(?://(.*))?$");
    private static final Pattern REFERENCE = Pattern.compile("^\\h*#(?:ifdef|ifndef)\\h+(" + IDENTIFIER + ")\\h*$");
    private static final Pattern INCLUDE = Pattern.compile("^\\h*#\\h*include\\h+\"([^\"]+)\"\\h*$");
    private static final Pattern SAFE_VALUE = Pattern.compile(TOKEN);
    // Public shader directive identifiers, not copied parser implementation.
    private static final Set<String> CONST_NAMES = Set.of("shadowMapResolution", "shadowDistance", "voxelDistance",
            "shadowDistanceRenderMul", "entityShadowDistanceMul", "shadowIntervalSize", "generateShadowMipmap",
            "generateShadowColorMipmap", "shadowHardwareFiltering", "shadowtex0Mipmap", "shadowtexMipmap",
            "shadowtex1Mipmap", "shadowtex0Nearest", "shadowtexNearest", "shadow0MinMagNearest",
            "shadowtex1Nearest", "shadow1MinMagNearest", "wetnessHalflife", "drynessHalflife",
            "eyeBrightnessHalflife", "centerDepthHalflife", "sunPathRotation", "ambientOcclusionLevel",
            "superSamplingLevel", "noiseTextureResolution");
    private static final Pattern INDEXED_CONST = Pattern.compile("(?:shadow(?:color|Color)[0-7](?:Mipmap|Nearest|MinMagNearest)|shadowHardwareFiltering[0-7])");

    private final Map<String, String> sources;
    private final Map<String, Option> options;
    private final Map<String, List<Declaration>> declarations;
    private final Set<String> conflictedNames;
    private final List<Diagnostic> diagnostics;

    private ShaderOptionCatalog(Map<String, String> sources, Map<String, Option> options,
                                Map<String, List<Declaration>> declarations, Set<String> conflicts,
                                List<Diagnostic> diagnostics) {
        this.sources = immutable(sources); this.options = immutable(options);
        var copied = new TreeMap<String, List<Declaration>>();
        declarations.forEach((name, values) -> copied.put(name, List.copyOf(values)));
        this.declarations = Collections.unmodifiableMap(copied);
        this.conflictedNames = Collections.unmodifiableSet(new TreeSet<>(conflicts));
        this.diagnostics = List.copyOf(diagnostics);
    }

    public Map<String, String> sources() { return sources; }
    public Map<String, Option> options() { return options; }
    public Set<String> conflictedNames() { return conflictedNames; }
    public List<Diagnostic> diagnostics() { return diagnostics; }

    /** Reads source resources only; does not extract archives or change the pack. */
    public static ShaderOptionCatalog read(ShaderPack pack) throws IOException {
        Objects.requireNonNull(pack, "pack");
        return pack.once("options", () -> readAll(pack));
    }

    private static ShaderOptionCatalog readAll(ShaderPack pack) throws IOException {
        var sources = new TreeMap<String, String>();
        long characters = 0;
        for (String resource : pack.resourceNames()) {
            if (isSource(resource)) {
                if (sources.size() == MAX_SOURCES) throw new IllegalArgumentException("Option source count exceeds " + MAX_SOURCES);
                String source = pack.readText(resource);
                characters += source.length();
                if (characters > MAX_CHARACTERS) throw new IllegalArgumentException("Option source inventory exceeds 64 Mi characters");
                sources.put(resource, source);
            }
        }
        return discover(sources);
    }

    /**
     * Files must use canonical paths relative to shaders/. Boolean references are
     * confirmed across the combined reachable source graph, matching installed Iris.
     * If no stage entry exists, each supplied source is treated as a logical entry.
     */
    public static ShaderOptionCatalog discover(Map<String, String> input) {
        Objects.requireNonNull(input, "sources");
        var entries = new TreeSet<String>();
        for (String resource : input.keySet()) if (isStage(resource)) entries.add(resource);
        if (entries.isEmpty()) entries.addAll(input.keySet());
        return discover(input, entries);
    }

    /** Exact entry selection is useful when callers already discovered the pack's programs. */
    public static ShaderOptionCatalog discover(Map<String, String> input, Collection<String> entryPoints) {
        Objects.requireNonNull(input, "sources"); Objects.requireNonNull(entryPoints, "entryPoints");
        if (input.size() > MAX_SOURCES) throw new IllegalArgumentException("Too many option source files");
        var sources = new TreeMap<String, String>();
        long characters = 0;
        for (var item : input.entrySet()) {
            validResource(item.getKey());
            String source = Objects.requireNonNull(item.getValue(), "source text");
            characters += source.length();
            if (characters > MAX_CHARACTERS) throw new IllegalArgumentException("Option source inventory exceeds 64 Mi characters");
            sources.put(item.getKey(), source);
        }
        var diagnostics = new ArrayList<Diagnostic>();
        var parsed = new TreeMap<String, ParsedFile>();
        int declarationCount = 0;
        for (var source : sources.entrySet()) {
            ParsedFile file = parse(source.getKey(), source.getValue(), diagnostics);
            declarationCount += file.declarations.size();
            if (declarationCount > MAX_DECLARATIONS) throw new IllegalArgumentException("Too many shader option declarations");
            parsed.put(source.getKey(), file);
        }
        for (var source : parsed.entrySet()) for (String included : source.getValue().includes) {
            if (!parsed.containsKey(included)) diagnostic(diagnostics, Severity.WARNING, "MISSING_INCLUDE_SOURCE",
                    new Location(source.getKey(), 0), "Option discovery has no source for literal include " + included);
        }
        var reachable = new HashSet<String>();
        var references = new HashSet<String>();
        var queue = new ArrayDeque<String>();
        for (String entry : new TreeSet<>(entryPoints)) {
            if (!parsed.containsKey(entry)) throw new IllegalArgumentException("Missing option entry source: " + entry);
            queue.addLast(entry);
        }
        while (!queue.isEmpty()) {
            String resource = queue.removeFirst();
            if (!reachable.add(resource)) continue;
            ParsedFile file = parsed.get(resource);
            references.addAll(file.references);
            for (String included : file.includes) if (parsed.containsKey(included)) queue.addLast(included);
        }
        var grouped = new TreeMap<String, List<Declaration>>();
        for (String resource : new TreeSet<>(reachable)) for (Declaration declaration : parsed.get(resource).declarations) {
            // Iris reference confirmation applies to boolean option declarations, including const bool.
            if ((declaration.kind == Kind.BOOLEAN_DEFINE || declaration.kind == Kind.BOOLEAN_CONST)
                    && !references.contains(declaration.name)) continue;
            grouped.computeIfAbsent(declaration.name, ignored -> new ArrayList<>()).add(declaration);
        }
        if (grouped.size() > MAX_OPTIONS) throw new IllegalArgumentException("Too many shader options");
        var options = new TreeMap<String, Option>();
        var conflicts = new TreeSet<String>();
        for (var group : grouped.entrySet()) {
            Declaration first = group.getValue().getFirst();
            boolean conflict = group.getValue().stream().anyMatch(other -> !agrees(first, other));
            if (conflict) {
                conflicts.add(group.getKey());
                diagnostic(diagnostics, Severity.ERROR, "CONFLICTING_DECLARATIONS", first.location,
                        "Option " + group.getKey() + " has conflicting kinds, defaults, types or ordered value lists; no occurrence can be overridden");
            } else {
                options.put(first.name, new Option(first.name, first.kind, first.defaultValue, first.values,
                        first.description, group.getValue().stream().map(Declaration::location).toList()));
            }
        }
        return new ShaderOptionCatalog(sources, options, grouped, conflicts, diagnostics);
    }

    /** Applies only recognized, nonconflicting, exact allowed values. Every saved key is retained. */
    public AppliedOptions apply(Map<String, String> overrides) {
        Objects.requireNonNull(overrides, "overrides");
        var preserved = new TreeMap<String, String>();
        overrides.forEach((name, value) -> preserved.put(Objects.requireNonNull(name), Objects.requireNonNull(value)));
        var applied = new TreeMap<String, String>();
        var notices = new ArrayList<>(diagnostics);
        var edits = new TreeMap<String, List<Edit>>();
        for (var item : preserved.entrySet()) {
            String name = item.getKey(), value = item.getValue();
            Option option = options.get(name);
            if (conflictedNames.contains(name)) {
                diagnostic(notices, Severity.ERROR, "CONFLICTED_OVERRIDE", new Location("<saved-options>", 0),
                        "Preserved but did not apply conflicting option " + name);
            } else if (option == null) {
                diagnostic(notices, Severity.WARNING, "UNKNOWN_OVERRIDE", new Location("<saved-options>", 0),
                        "Preserved unknown or unsupported option " + name + " without changing source");
            } else if (!option.allowedValues.contains(value)) {
                diagnostic(notices, Severity.ERROR, "INVALID_OVERRIDE", new Location("<saved-options>", 0),
                        "Preserved invalid value for " + name + "; expected one of " + option.allowedValues);
            } else {
                applied.put(name, value);
                if (option.defaultValue.equals(value)) continue;
                for (Declaration declaration : declarations.get(name)) {
                    String replacement = value;
                    if (declaration.kind == Kind.BOOLEAN_DEFINE) replacement = value.equals("true") ? "" : "//";
                    edits.computeIfAbsent(declaration.location.resource, ignored -> new ArrayList<>())
                            .add(new Edit(declaration.editStart, declaration.editEnd, replacement));
                }
            }
        }
        var changed = new TreeMap<>(sources);
        for (var file : edits.entrySet()) {
            StringBuilder text = new StringBuilder(sources.get(file.getKey()));
            file.getValue().sort(Comparator.comparingInt(Edit::start).reversed());
            for (Edit edit : file.getValue()) text.replace(edit.start, edit.end, edit.replacement);
            changed.put(file.getKey(), text.toString());
        }
        return new AppliedOptions(changed, applied, preserved, notices);
    }

    private static ParsedFile parse(String resource, String source, List<Diagnostic> diagnostics) {
        var declarations = new ArrayList<Declaration>();
        var references = new HashSet<String>();
        var includes = new TreeSet<String>();
        int start = 0, lineNumber = 1;
        boolean inBlock = false, continued = false;
        while (start < source.length()) {
            if (lineNumber > 1_000_000) throw new IllegalArgumentException("Option source exceeds 1000000 physical lines");
            int end = start;
            while (end < source.length() && source.charAt(end) != '\n' && source.charAt(end) != '\r') end++;
            String line = source.substring(start, end);
            CommentState masked = comments(line, inBlock);
            Location location = new Location(resource, lineNumber);
            boolean endsInContinuation = line.endsWith("\\");
            if (!inBlock && !continued && !endsInContinuation) {
                Matcher reference = REFERENCE.matcher(line);
                if (reference.matches()) references.add(reference.group(1));
                Matcher include = INCLUDE.matcher(masked.visible);
                if (include.matches()) {
                    try {
                        String target = resolve(resource, include.group(1));
                        includes.add(target);
                    } catch (IllegalArgumentException error) {
                        diagnostic(diagnostics, Severity.WARNING, "UNSUPPORTED_INCLUDE", location, error.getMessage());
                    }
                } else if (masked.visible.stripLeading().startsWith("#include")) {
                    diagnostic(diagnostics, Severity.WARNING, "UNSUPPORTED_INCLUDE", location,
                            "Boolean option discovery requires literal quoted includes");
                }
                Declaration declaration = declaration(line, start, location, diagnostics);
                if (declaration != null) {
                    if (declarations.size() == MAX_DECLARATIONS) throw new IllegalArgumentException("Too many shader option declarations");
                    declarations.add(declaration);
                }
            } else if (line.contains("#define") && hasValueListComment(line) && !inBlock) {
                diagnostic(diagnostics, Severity.WARNING, "CONTINUED_DECLARATION", location,
                        "Multiline option declarations are unsupported and preserved unchanged");
            }
            inBlock = masked.inBlock; continued = endsInContinuation;
            if (end < source.length() && source.charAt(end) == '\r') end++;
            if (end < source.length() && source.charAt(end) == '\n') end++;
            start = end; lineNumber++;
        }
        return new ParsedFile(List.copyOf(declarations), Set.copyOf(references), Set.copyOf(includes));
    }

    private static Declaration declaration(String line, int offset, Location location, List<Diagnostic> diagnostics) {
        Matcher define = DEFINE.matcher(line);
        if (define.matches()) {
            String name = define.group(3), tail = define.group(4);
            Matcher bool = BOOLEAN_TAIL.matcher(tail);
            if (bool.matches()) {
                boolean disabled = define.group(2) != null;
                int marker = disabled ? define.start(2) : define.end(1);
                return new Declaration(name, Kind.BOOLEAN_DEFINE, "bool", Boolean.toString(!disabled),
                        List.of("false", "true"), description(bool.group(1)), location,
                        offset + marker, offset + marker + (disabled ? 2 : 0));
            }
            if (define.group(2) != null) {
                if (hasValueListComment(tail)) diagnostic(diagnostics, Severity.WARNING, "COMMENTED_VALUE_DEFINE", location,
                        "Only boolean defines may be disabled with a leading line comment");
                return null;
            }
            Matcher value = VALUE_TAIL.matcher(tail);
            if (value.matches()) {
                List<String> allowed = values(value.group(4), value.group(2), location, diagnostics);
                if (allowed == null) return null;
                return new Declaration(name, Kind.VALUE_DEFINE, "token", value.group(2), allowed,
                        description(value.group(4)), location, offset + define.start(4) + value.start(2),
                        offset + define.start(4) + value.end(2));
            }
            if (hasValueListComment(tail)) diagnostic(diagnostics, Severity.WARNING, "UNSUPPORTED_DECLARATION", location,
                    "Option values must be single numeric or identifier tokens, not expressions or function-like macros");
            return null;
        }
        Matcher constant = CONSTANT.matcher(line);
        if (!constant.matches()) return null;
        String type = constant.group(1), name = constant.group(2), value = constant.group(3);
        if (!CONST_NAMES.contains(name) && !INDEXED_CONST.matcher(name).matches()) {
            if (constant.group(4) != null && constant.group(4).contains("["))
                diagnostic(diagnostics, Severity.WARNING, "UNSUPPORTED_CONST", location,
                        "Constant " + name + " is outside the supported configurable directive names");
            return null;
        }
        List<String> allowed;
        Kind kind;
        if (type.equals("bool")) {
            if (!value.equals("true") && !value.equals("false")) return null;
            allowed = List.of("false", "true"); kind = Kind.BOOLEAN_CONST;
        } else {
            allowed = values(constant.group(4), value, location, diagnostics);
            if (allowed == null) return null;
            kind = Kind.VALUE_CONST;
        }
        return new Declaration(name, kind, type, value, allowed, description(constant.group(4)), location,
                offset + constant.start(3), offset + constant.end(3));
    }

    private static List<String> values(String comment, String defaultValue, Location location, List<Diagnostic> diagnostics) {
        if (comment == null || comment.indexOf('[') < 0) return null;
        int opening = comment.indexOf('['), closing = comment.indexOf(']', opening);
        if (closing < 0) {
            diagnostic(diagnostics, Severity.WARNING, "MALFORMED_VALUES", location, "Unclosed option value list"); return null;
        }
        String inside = comment.substring(opening + 1, closing).trim();
        var allowed = new ArrayList<String>();
        for (String token : inside.split(" +", -1)) {
            if (!SAFE_VALUE.matcher(token).matches()) {
                diagnostic(diagnostics, Severity.WARNING, "UNSUPPORTED_VALUE", location,
                        "Allowed values must be single tokens separated by spaces; declaration was preserved"); return null;
            }
            allowed.add(token);
        }
        if (!allowed.contains(defaultValue)) allowed.add(defaultValue);
        return List.copyOf(allowed);
    }

    private static String description(String comment) {
        if (comment == null) return "";
        int opening = comment.indexOf('['), closing = comment.indexOf(']', opening);
        return (opening >= 0 && closing >= 0 ? comment.substring(0, opening) + comment.substring(closing + 1) : comment).trim();
    }

    private static boolean hasValueListComment(String text) {
        int slash = text.indexOf("//");
        return slash >= 0 && text.indexOf('[', slash + 2) >= 0;
    }

    private static boolean agrees(Declaration first, Declaration second) {
        return first.kind == second.kind && first.type.equals(second.type)
                && first.defaultValue.equals(second.defaultValue) && first.values.equals(second.values);
    }

    private static CommentState comments(String line, boolean inBlock) {
        StringBuilder visible = new StringBuilder(line);
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i), next = i + 1 < line.length() ? line.charAt(i + 1) : '\0';
            if (inBlock) {
                visible.setCharAt(i, ' ');
                if (ch == '*' && next == '/') { visible.setCharAt(++i, ' '); inBlock = false; }
            } else if (quoted) {
                if (ch == '\\') i++;
                else if (ch == '"') quoted = false;
            } else if (ch == '"') quoted = true;
            else if (ch == '/' && next == '/') {
                for (int j = i; j < line.length(); j++) visible.setCharAt(j, ' ');
                break;
            } else if (ch == '/' && next == '*') {
                visible.setCharAt(i, ' '); visible.setCharAt(++i, ' '); inBlock = true;
            }
        }
        return new CommentState(inBlock, visible.toString());
    }

    private static String resolve(String source, String include) {
        if (include.indexOf('\\') >= 0 || include.indexOf(':') >= 0)
            throw new IllegalArgumentException("Invalid literal option include path");
        String base = include.startsWith("/") ? "" : source.substring(0, Math.max(0, source.lastIndexOf('/') + 1));
        var segments = new ArrayDeque<String>();
        for (String segment : (base + (include.startsWith("/") ? include.substring(1) : include)).split("/", -1)) {
            if (segment.equals("..")) {
                if (segments.isEmpty()) throw new IllegalArgumentException("Option include escapes shader root");
                segments.removeLast();
            } else if (segment.equals(".")) continue;
            else if (segment.isEmpty()) throw new IllegalArgumentException("Empty path segment in option include");
            else segments.addLast(segment);
        }
        String result = String.join("/", segments); validResource(result); return result;
    }

    private static void validResource(String resource) {
        Objects.requireNonNull(resource, "resource");
        if (resource.isEmpty() || resource.length() > 4096 || resource.startsWith("/")
                || resource.indexOf('\\') >= 0 || resource.indexOf(':') >= 0 || resource.chars().anyMatch(c -> c < 32))
            throw new IllegalArgumentException("Noncanonical shader source path");
        for (String part : resource.split("/", -1))
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new IllegalArgumentException("Noncanonical shader source path");
    }
    private static boolean isStage(String resource) { return resource.matches(".*\\.(?:vsh|fsh|gsh|csh|tcs|tes|msh|tsh)$"); }
    private static boolean isSource(String resource) { return isStage(resource) || resource.endsWith(".glsl") || resource.endsWith(".inc"); }
    private static void diagnostic(List<Diagnostic> result, Severity severity, String code, Location location, String text) {
        if (result.size() >= 20_000) throw new IllegalArgumentException("Shader option diagnostics exceed 20000 entries");
        result.add(new Diagnostic(severity, code, location.resource, location.line, text));
    }
    private static <T> Map<String, T> immutable(Map<String, T> values) { return Collections.unmodifiableMap(new TreeMap<>(values)); }
}
