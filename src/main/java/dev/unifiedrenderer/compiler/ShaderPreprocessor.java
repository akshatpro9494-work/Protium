package dev.unifiedrenderer.compiler;

import dev.unifiedrenderer.shader.ShaderPack;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.anarres.cpp.Feature;
import org.anarres.cpp.LexerException;
import org.anarres.cpp.LexerSource;
import org.anarres.cpp.Preprocessor;
import org.anarres.cpp.PreprocessorListener;
import org.anarres.cpp.Source;
import org.anarres.cpp.Token;
import org.anarres.cpp.VirtualFile;
import org.anarres.cpp.VirtualFileSystem;

/**
 * Shader-pack preprocessing using original Apache-2.0 JCPP 1.4.14 and a pack-only VFS.
 * GLSL version/extension/pragma directives and active comments survive preprocessing.
 * JCPP implements macros and integer conditional expressions. This is not GLSL validation,
 * an Iris compatibility declaration, Vulkan translation, or a renderer. No sources are saved.
 */
public final class ShaderPreprocessor implements AutoCloseable {
    public record Limits(int maxInputBytes, int maxOutputBytes, int maxDependencies,
                         int maxIncludeRequests, int maxIncludeDepth, long maxTokens,
                         int maxMacros, int maxMacroBytes, int maxDiagnosticsBytes) {
        public static Limits defaults() { return new Limits(16 << 20, 32 << 20, 8192, 8192, 64, 8_000_000, 2048, 1 << 20, 64 << 10); }
        public Limits {
            if (maxInputBytes < 1 || maxOutputBytes < 1 || maxDependencies < 1 || maxIncludeRequests < 1
                    || maxIncludeDepth < 1 || maxIncludeDepth > 256 || maxTokens < 1 || maxMacros < 0
                    || maxMacroBytes < 1 || maxDiagnosticsBytes < 1) throw new IllegalArgumentException("Invalid preprocessing limits");
        }
    }
    public record LineDirective(int outputLine, int nextSourceLine, String resource) {}
    public record Statistics(int includeRequests, int dependencies, long sourceBytes, long outputTokens) {}
    public record Result(String source, Map<String, String> dependencyHashes, String diagnostics,
                         String outputHash, List<LineDirective> lineDirectives, Map<Integer, String> sourceIds,
                         Statistics statistics) {
        public Result {
            dependencyHashes = Collections.unmodifiableMap(new LinkedHashMap<>(dependencyHashes));
            lineDirectives = List.copyOf(lineDirectives);
            sourceIds = Collections.unmodifiableMap(new LinkedHashMap<>(sourceIds));
        }
    }
    public static final class PreprocessException extends IOException {
        private static final long serialVersionUID = 1L;
        public PreprocessException(String message) { super(message); }
        public PreprocessException(String message, Throwable cause) { super(message, cause); }
    }
    private static final class LimitFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        LimitFailure(String message) { super(message); }
        LimitFailure(IOException cause) { super(cause.getMessage(), cause); }
    }
    private static final Pattern VERSION = Pattern.compile("#\\h*version\\h+(\\d+)(?![A-Za-z0-9_.])(?:\\h+([A-Za-z]+)(?![A-Za-z0-9_]))?");
    private static final Pattern PRAGMA_ONCE = Pattern.compile("#\\h*pragma\\h+once(?:\\h|/|$).*");
    private static final Pattern C_LINE = Pattern.compile("#(?:line)?\\s+(\\d+)\\s+\"([^\"]+)\"(?:\\s+\\d+)*\\s*");
    private final Limits limits;
    private boolean closed;

    public ShaderPreprocessor() { this(Limits.defaults()); }
    public ShaderPreprocessor(Limits limits) { this.limits = Objects.requireNonNull(limits); }

    /** A held pack does each source only once for the same settings. */
    public Result preprocess(ShaderPack pack, String resource, Map<String, String> predefinedMacros,
                             Map<String, String> sourceOverrides) throws IOException {
        Objects.requireNonNull(pack);
        return pack.once(List.of("source", resource, limits, Map.copyOf(predefinedMacros), Map.copyOf(sourceOverrides)),
                () -> work(pack, resource, predefinedMacros, sourceOverrides));
    }

    private synchronized Result work(ShaderPack pack, String resource, Map<String, String> predefinedMacros,
                                     Map<String, String> sourceOverrides) throws IOException {
        requireOpen();
        validatePath(resource, false);
        if (!pack.contains(resource)) throw new PreprocessException("Missing shader resource: " + resource);
        Context context = new Context(pack, resource, validateOverrides(pack, sourceOverrides), null);
        String root = context.load(resource);
        return run(context, root, predefinedMacros, version(root, resource, true));
    }

    /** No filesystem is available to this text entry point; active includes fail. */
    public synchronized Result preprocessText(String source, Map<String, String> predefinedMacros) throws IOException {
        requireOpen(); Objects.requireNonNull(source);
        Context context = new Context(null, "memory.glsl", Map.of(), source);
        String root = context.load(context.root);
        return run(context, root, predefinedMacros, version(root, context.root, false));
    }

    private Result run(Context context, String root, Map<String, String> definitions, Dialect dialect) throws IOException {
        Map<String, String> macros = validateMacros(definitions);
        try (BoundedPreprocessor engine = new BoundedPreprocessor(context)) {
            context.engine = engine;
            engine.setFileSystem(context);
            engine.setQuoteIncludePath(List.of()); engine.setSystemIncludePath(List.of()); engine.setFrameworksPath(List.of());
            engine.addFeatures(Feature.KEEPCOMMENTS, Feature.LINEMARKERS);
            engine.setListener(context);
            for (var macro : macros.entrySet()) engine.addMacro(macro.getKey(), macro.getValue());
            if (dialect.version() > 0) engine.addMacro("__VERSION__", Integer.toString(dialect.version()));
            if (dialect.version() == 100 || dialect.profile().equals("es")) engine.addMacro("GL_ES", "1");
            else if (dialect.profile().equals("compatibility")) engine.addMacro("GL_compatibility_profile", "1");
            else if (dialect.version() >= 150) engine.addMacro("GL_core_profile", "1");
            engine.addInput(new GlslSource(context, context.root, root));
            StringBuilder output = new StringBuilder();
            List<LineDirective> mappings = new ArrayList<>();
            long outputBytes = 0, tokens = 0;
            int outputLine = 1;
            boolean versionEmitted = dialect.version() == 0;
            Token previous = null;
            while (true) {
                Token token = engine.token();
                if (token.getType() == Token.EOF) break;
                if (++tokens > limits.maxTokens()) throw new PreprocessException("Preprocessed token budget exceeded");
                String text = token.getText();
                if (text == null) throw new PreprocessException("Preprocessor returned a token without text");
                if (token.getType() == Token.P_LINE) {
                    Matcher match = C_LINE.matcher(text);
                    if (!match.matches()) throw new PreprocessException("Unsupported preprocessor line marker");
                    if (!versionEmitted) continue;
                    int sourceLine = Integer.parseInt(match.group(1));
                    String resource = match.group(2);
                    Integer id = context.ids.get(resource);
                    if (id == null) throw new PreprocessException("Unknown line-marker source: " + resource);
                    text = "#line " + sourceLine + " " + id + "\n";
                    mappings.add(new LineDirective(outputLine, sourceLine, resource));
                }
                if (token.getType() == Token.STRING && VERSION.matcher(text).lookingAt()) versionEmitted = true;
                if (token.getType() == Token.STRING && PRAGMA_ONCE.matcher(text).matches()) {
                    throw new PreprocessException("Active #pragma once is unsupported; use a macro include guard");
                }
                if (needsSeparator(previous, token, output)) text = " " + text;
                outputBytes += text.getBytes(StandardCharsets.UTF_8).length;
                if (outputBytes > limits.maxOutputBytes()) throw new PreprocessException("Preprocessed output byte budget exceeded");
                output.append(text);
                for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') outputLine++;
                previous = token;
            }
            if (context.conditionDepth != 0) throw new PreprocessException("Unterminated conditional directive in shader inputs");
            String source = output.toString();
            Map<Integer, String> sourceIds = new LinkedHashMap<>();
            context.ids.forEach((name, id) -> sourceIds.put(id, name));
            return new Result(source, context.hashes, context.diagnostics.toString(), hash(source.getBytes(StandardCharsets.UTF_8)),
                    mappings, sourceIds, new Statistics(context.requests, context.cache.size(), context.sourceBytes, tokens));
        } catch (LexerException | LimitFailure error) {
            throw new PreprocessException("Shader preprocessing failed: " + error.getMessage(), error);
        } catch (ArithmeticException error) {
            throw new PreprocessException("Invalid integer conditional expression: " + error.getMessage(), error);
        } catch (StackOverflowError error) {
            // JCPP recursively evaluates expressions before returning tokens to our budget checks.
            // Recover only at this invocation boundary; do not catch other VM/resource failures.
            throw new PreprocessException("Shader preprocessing recursion limit exceeded in " + context.root, error);
        }
    }

    private static boolean needsSeparator(Token previous, Token current, StringBuilder output) {
        if (previous == null || output.isEmpty() || current.getText().isEmpty()) return false;
        char left = output.charAt(output.length() - 1), right = current.getText().charAt(0);
        if (Character.isWhitespace(left) || Character.isWhitespace(right)) return false;
        boolean leftWord = Character.isLetterOrDigit(left) || left == '_';
        boolean rightWord = Character.isLetterOrDigit(right) || right == '_';
        if (leftWord && rightWord) return true;
        return (right == '=' && "+-*/%&|^<>=!".indexOf(left) >= 0)
                || (left == '+' && right == '+') || (left == '-' && right == '-') || (left == '/' && (right == '/' || right == '*'))
                || (left == '<' && (right == '<' || right == '=')) || (left == '>' && (right == '>' || right == '='))
                || (left == '&' && right == '&') || (left == '|' && right == '|') || (left == '=' && right == '=')
                || (left == '!' && right == '=') || (left == '.' && Character.isDigit(right)) || (Character.isDigit(left) && right == '.');
    }

    private final class Context implements VirtualFileSystem, PreprocessorListener {
        final ShaderPack pack;
        final String root, memory;
        final Map<String, String> overrides;
        final Map<String, String> cache = new LinkedHashMap<>(), hashes = new LinkedHashMap<>();
        final Map<String, Integer> ids = new LinkedHashMap<>();
        final StringBuilder diagnostics = new StringBuilder();
        BoundedPreprocessor engine;
        int requests, openFiles, conditionDepth;
        long sourceBytes, lexicalTokens, operations, diagnosticBytes;
        Context(ShaderPack pack, String root, Map<String, String> overrides, String memory) {
            this.pack = pack; this.root = root; this.overrides = overrides; this.memory = memory;
        }
        String load(String name) throws IOException {
            if (cache.containsKey(name)) return cache.get(name);
            int dependencyLimit = pack == null ? limits.maxDependencies() : Math.min(limits.maxDependencies(), pack.limits().maxIncludeVisits());
            if (cache.size() >= dependencyLimit) throw new PreprocessException("Active dependency count limit exceeded");
            String text;
            if (pack == null) {
                if (!name.equals(root)) throw new PreprocessException("Text preprocessing has no include filesystem");
                text = memory;
            } else {
                if (!pack.contains(name)) throw new PreprocessException("Missing shader resource: " + name);
                text = overrides.containsKey(name) ? overrides.get(name) : pack.readText(name);
            }
            if (text.indexOf('\0') >= 0) throw new PreprocessException("NUL in shader source: " + name);
            if (text.length() > limits.maxInputBytes() - sourceBytes) throw new PreprocessException("Aggregate active source byte budget exceeded");
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > limits.maxInputBytes() - sourceBytes) throw new PreprocessException("Aggregate active source byte budget exceeded");
            sourceBytes += bytes.length;
            cache.put(name, text); hashes.put(name, hash(bytes)); ids.put(name, ids.size());
            return text;
        }
        @Override public VirtualFile getFile(String path) { return file(path); }
        @Override public VirtualFile getFile(String directory, String name) { return file(name.startsWith("/") ? name : directory + "/" + name); }
        VirtualFile file(String path) {
            try { return new PackFile(this, normalize(path)); }
            catch (PreprocessException error) { throw new LimitFailure(error); }
        }
        @Override public void handleWarning(Source source, int line, int column, String message) {
            String entry = source.getName() + ":" + line + ":" + column + ": " + message + "\n";
            diagnosticBytes += entry.getBytes(StandardCharsets.UTF_8).length;
            if (diagnosticBytes > limits.maxDiagnosticsBytes()) throw new LimitFailure("Preprocessing diagnostic budget exceeded");
            diagnostics.append(entry);
        }
        @Override public void handleError(Source source, int line, int column, String message) throws LexerException {
            throw new LexerException((source == null ? root : source.getName()) + ":" + line + ":" + column + ": " + message);
        }
        @Override public void handleSourceChange(Source source, SourceChangeEvent event) {
            if (source instanceof GlslSource) {
                int depthLimit = pack == null ? limits.maxIncludeDepth() : Math.min(limits.maxIncludeDepth(), pack.limits().maxIncludeDepth());
                if (event == SourceChangeEvent.PUSH && ++openFiles > depthLimit) throw new LimitFailure("Include nesting limit exceeded (possible unguarded cycle)");
                if (event == SourceChangeEvent.POP) openFiles--;
            }
        }
    }

    private final class PackFile implements VirtualFile {
        final Context context; final String path;
        PackFile(Context context, String path) { this.context = context; this.path = path; }
        @Override public boolean isFile() {
            if (context.pack == null) return false;
            try { return !path.isEmpty() && context.pack.contains(path); }
            catch (IOException error) { throw new LimitFailure(error); }
        }
        @Override public String getPath() { return path; }
        @Override public String getName() { return path; }
        @Override public VirtualFile getParentFile() {
            int slash = path.lastIndexOf('/');
            return new PackFile(context, slash < 0 ? "" : path.substring(0, slash));
        }
        @Override public VirtualFile getChildFile(String name) { return context.file(name.startsWith("/") || path.isEmpty() ? name : path + "/" + name); }
        @Override public Source getSource() throws IOException {
            int requestLimit = context.pack == null ? limits.maxIncludeRequests() : Math.min(limits.maxIncludeRequests(), context.pack.limits().maxIncludeVisits());
            if (++context.requests > requestLimit) throw new PreprocessException("Active include request limit exceeded");
            return new GlslSource(context, path, context.load(path));
        }
    }

    private final class BoundedPreprocessor extends Preprocessor {
        final Context context;
        BoundedPreprocessor(Context context) { this.context = context; }
        @Override protected void push_source(Source source, boolean autopop) {
            if (++context.operations > limits.maxTokens()) throw new LimitFailure("Macro/source operation budget exceeded");
            super.push_source(source, autopop);
            updateFileMacro();
        }
        @Override protected Token pop_source(boolean marker) throws IOException {
            Token result = super.pop_source(marker);
            updateFileMacro();
            return result;
        }
        private void updateFileMacro() {
            Source source = getSource();
            if (source == null) return;
            Integer id = context.ids.get(source.getPath());
            if (id == null) return;
            try { addMacro("__FILE__", Integer.toString(id)); }
            catch (LexerException error) { throw new LimitFailure("Could not establish GLSL source number"); }
        }
    }

    /** Preserve GLSL directives as opaque STRING tokens; JCPP still controls branch activity. */
    private final class GlslSource extends LexerSource {
        final Context context; final String path;
        final ArrayDeque<Token> queued = new ArrayDeque<>();
        GlslSource(Context context, String path, String source) {
            super(new StringReader(ended(source.startsWith("\ufeff") ? source.substring(1) : source)), true);
            this.context = context; this.path = path;
        }
        /** JCPP loses its place when a file ends in an include without a line end. */
        private static String ended(String source) { return source.endsWith("\n") ? source : source + "\n"; }
        @Override public String getPath() { return path; }
        @Override public String getName() { return path; }
        @Override public Token token() throws IOException, LexerException {
            if (++context.lexicalTokens > limits.maxTokens()) throw new PreprocessException("Source lexical-token budget exceeded");
            if (!queued.isEmpty()) return queued.removeFirst();
            Token first = super.token();
            if (first.getType() != Token.HASH) return first;
            Token word;
            do { word = super.token(); queued.addLast(word); }
            while (word.getType() == Token.WHITESPACE || word.getType() == Token.CCOMMENT || word.getType() == Token.CPPCOMMENT);
            if (word.getType() != Token.IDENTIFIER) return first;
            String directive = word.getText();
            if (directive.equals("if") || directive.equals("ifdef") || directive.equals("ifndef")) {
                if (++context.conditionDepth > 256) throw new PreprocessException("Conditional nesting exceeds 256");
            } else if (directive.equals("endif")) {
                if (--context.conditionDepth < 0) throw new PreprocessException(path + ":" + first.getLine() + ": unmatched #endif");
            }
            if (directive.equals("line")) throw new PreprocessException(path + ":" + first.getLine() + ": user-authored #line is unsupported; generated source mappings are available");
            if (!directive.equals("version") && !directive.equals("extension") && !directive.equals("pragma")) return first;
            StringBuilder text = new StringBuilder(first.getText());
            while (!queued.isEmpty()) text.append(queued.removeFirst().getText());
            Token next;
            while ((next = super.token()).getType() != Token.NL && next.getType() != Token.EOF) text.append(next.getText());
            queued.addLast(next);
            return new Token(Token.STRING, first.getLine(), first.getColumn(), text.toString(), text.toString());
        }
    }

    private Map<String, String> validateMacros(Map<String, String> definitions) throws PreprocessException {
        Objects.requireNonNull(definitions);
        if (definitions.size() > limits.maxMacros()) throw new PreprocessException("Predefined macro count exceeds limit");
        Map<String, String> result = new LinkedHashMap<>(); long bytes = 0;
        for (var entry : definitions.entrySet()) {
            String name = Objects.requireNonNull(entry.getKey()), value = Objects.requireNonNull(entry.getValue());
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]*") || name.contains("__")) throw new PreprocessException("Invalid or reserved predefined macro: " + name);
            if (name.equals("GL_ES") || name.equals("GL_core_profile") || name.equals("GL_compatibility_profile")) {
                throw new PreprocessException("Reserved dialect macro is derived from #version: " + name);
            }
            if (value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) throw new PreprocessException("Predefined macro must be one line: " + name);
            if ((long) name.length() + value.length() > limits.maxMacroBytes() - bytes) throw new PreprocessException("Predefined macro byte budget exceeded");
            bytes += name.getBytes(StandardCharsets.UTF_8).length + (long) value.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > limits.maxMacroBytes()) throw new PreprocessException("Predefined macro byte budget exceeded");
            result.put(name, value);
        }
        return result;
    }
    private Map<String, String> validateOverrides(ShaderPack pack, Map<String, String> overrides) throws IOException {
        Objects.requireNonNull(overrides);
        if (overrides.size() > limits.maxDependencies()) throw new PreprocessException("Source override count exceeds limit");
        Map<String, String> result = new LinkedHashMap<>(); long size = 0;
        for (var entry : overrides.entrySet()) {
            validatePath(entry.getKey(), false);
            if (!pack.contains(entry.getKey())) throw new PreprocessException("Override is not an indexed shader resource: " + entry.getKey());
            String source = Objects.requireNonNull(entry.getValue()); size += source.length();
            if (size > limits.maxInputBytes()) throw new PreprocessException("Source override character budget exceeded");
            if (source.indexOf('\0') >= 0) throw new PreprocessException("NUL in source override");
            result.put(entry.getKey(), source);
        }
        return result;
    }
    private static String normalize(String path) throws PreprocessException {
        validatePath(path, true);
        List<String> parts = new ArrayList<>();
        String relative = path.startsWith("/") ? path.substring(1) : path;
        if (relative.isEmpty()) return "";
        for (String part : relative.split("/", -1)) {
            if (part.isEmpty()) throw new PreprocessException("Empty include path component");
            if (part.equals(".")) continue;
            if (part.equals("..")) {
                if (parts.isEmpty()) throw new PreprocessException("Include escapes shaders/ root: " + path);
                parts.removeLast();
            } else parts.add(part);
        }
        return String.join("/", parts);
    }
    private static void validatePath(String path, boolean allowRoot) throws PreprocessException {
        if (path == null || (!allowRoot && path.isEmpty()) || path.length() > 4096 || path.indexOf('"') >= 0
                || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0 || path.chars().anyMatch(ch -> ch < 32)) throw new PreprocessException("Invalid shader source identity");
    }
    private record Dialect(int version, String profile) {}
    private static Dialect version(String source, String name, boolean required) throws PreprocessException {
        int cursor = source.startsWith("\ufeff") ? 1 : 0;
        while (cursor < source.length()) {
            if (Character.isWhitespace(source.charAt(cursor))) { cursor++; continue; }
            if (source.startsWith("//", cursor)) { int end = source.indexOf('\n', cursor); cursor = end < 0 ? source.length() : end + 1; continue; }
            if (source.startsWith("/*", cursor)) {
                int end = source.indexOf("*/", cursor + 2);
                if (end < 0) throw new PreprocessException("Unterminated leading comment: " + name);
                cursor = end + 2; continue;
            }
            break;
        }
        Matcher matcher = VERSION.matcher(source.substring(cursor));
        if (!matcher.lookingAt()) {
            if (source.substring(cursor).matches("(?s)#\\h*version\\b.*")) throw new PreprocessException("Invalid GLSL version directive: " + name);
            if (required) throw new PreprocessException("Shader stage requires a leading #version: " + name);
            return new Dialect(0, "");
        }
        String tail = source.substring(cursor + matcher.end());
        int newline = tail.indexOf('\n');
        tail = (newline < 0 ? tail : tail.substring(0, newline)).strip();
        if (!tail.isEmpty() && !tail.startsWith("//") && !tail.startsWith("/*")) {
            throw new PreprocessException("Unexpected tokens in GLSL version directive: " + name);
        }
        try {
            int number = Integer.parseInt(matcher.group(1));
            String profile = matcher.group(2) == null ? "" : matcher.group(2);
            if (number < 1 || (!profile.isEmpty() && !List.of("core", "compatibility", "es").contains(profile))) {
                throw new PreprocessException("Invalid GLSL version/profile: " + name);
            }
            return new Dialect(number, profile);
        }
        catch (NumberFormatException error) { throw new PreprocessException("Invalid GLSL version", error); }
    }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private void requireOpen() { if (closed) throw new IllegalStateException("Preprocessor is closed"); }
    @Override public synchronized void close() { closed = true; }
}
