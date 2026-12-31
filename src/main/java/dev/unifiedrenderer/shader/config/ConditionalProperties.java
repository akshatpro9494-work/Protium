package dev.unifiedrenderer.shader.config;

import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.ShaderPackException;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog;
import org.anarres.cpp.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Evaluates pack properties with explicit option/environment macros. Never reads includes or writes settings. */
public final class ConditionalProperties {
    private static final int MAX_INPUT = 4 << 20, MAX_OUTPUT = 16 << 20, MAX_TOKENS = 2_000_000;
    private static final String ESCAPE = "UR_PROPERTIES_BACKSLASH_7E23";
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*");
    private static final Pattern DIRECTIVE = Pattern.compile("^#\\h*([A-Za-z_][A-Za-z_0-9]*)(.*)$");
    private static final Set<String> DIRECTIVES = Set.of("if", "ifdef", "ifndef", "elif", "else", "endif", "define", "undef", "error", "warning");

    public record Result(Map<String, String> values, List<String> duplicateKeys, List<String> warnings,
                         String processedText, Map<String, String> inputMacros) {
        public Result {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
            duplicateKeys = List.copyOf(duplicateKeys); warnings = List.copyOf(warnings);
            inputMacros = Collections.unmodifiableMap(new TreeMap<>(inputMacros));
        }
    }

    private ConditionalProperties() { }

    public static Result read(ShaderPack pack, String resource, Map<String, String> macros) throws IOException {
        return preprocess(pack.contains(resource) ? pack.read(resource) : new byte[0], macros);
    }

    /** False boolean options are absent; constants are macros only in properties, never in shader source. */
    public static Map<String, String> optionMacros(ShaderOptionCatalog catalog, ShaderOptionCatalog.AppliedOptions applied) {
        if (applied.hasErrors() || !catalog.conflictedNames().isEmpty())
            throw new IllegalArgumentException("Cannot evaluate properties with rejected or conflicting options");
        var macros = new TreeMap<String, String>();
        for (var option : catalog.options().values()) {
            String value = applied.appliedOverrides().getOrDefault(option.name(), option.defaultValue());
            switch (option.kind()) {
                case BOOLEAN_DEFINE, BOOLEAN_CONST -> { if (value.equals("true")) macros.put(option.name(), ""); }
                case VALUE_DEFINE, VALUE_CONST -> macros.put(option.name(), value);
            }
        }
        return Collections.unmodifiableMap(macros);
    }

    public static Result preprocess(byte[] bytes, Map<String, String> macros) throws IOException {
        Objects.requireNonNull(bytes, "bytes"); Objects.requireNonNull(macros, "macros");
        if (bytes.length > MAX_INPUT || macros.size() > 20_000) throw invalid("Properties input or macro count exceeds its limit");
        String source = new String(bytes, StandardCharsets.ISO_8859_1);
        if (source.contains(ESCAPE) || source.indexOf('\0') >= 0) throw invalid("Properties contain a reserved escape marker or NUL");
        var snapshot = new TreeMap<String, String>();
        long macroCharacters = 0;
        for (var entry : macros.entrySet()) {
            String name = Objects.requireNonNull(entry.getKey(), "macro name"), value = Objects.requireNonNull(entry.getValue(), "macro value");
            if (!IDENTIFIER.matcher(name).matches() || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                    || value.indexOf('\0') >= 0 || name.contains(ESCAPE) || value.contains(ESCAPE))
                throw invalid("Invalid property macro: " + name);
            macroCharacters += name.length() + value.length();
            if (macroCharacters > MAX_INPUT) throw invalid("Property macros exceed 4 Mi characters");
            snapshot.put(name, value);
        }
        var warnings = new ArrayList<String>();
        String input = prepare(source);
        StringBuilder output = new StringBuilder();
        try (Preprocessor pp = new Preprocessor() {
            private long pushes;
            @Override protected void push_source(Source nested, boolean autoPop) {
                if (++pushes > MAX_TOKENS) throw new IllegalArgumentException("Property macro expansion exceeds source budget");
                super.push_source(nested, autoPop);
            }
        }) {
            // Replace JCPP's host filesystem before accepting any source, including inactive directives.
            pp.setFileSystem(new VirtualFileSystem() {
                @Override public VirtualFile getFile(String path) { throw new IllegalArgumentException("Property includes are unsupported"); }
                @Override public VirtualFile getFile(String directory, String path) { return getFile(path); }
            });
            pp.setListener(new PreprocessorListener() {
                @Override public void handleWarning(Source s, int line, int column, String message) throws LexerException {
                    if (warnings.size() == 1000) throw new LexerException("Too many property preprocessing warnings");
                    warnings.add("processed line " + line + ": " + message);
                }
                @Override public void handleError(Source s, int line, int column, String message) throws LexerException {
                    throw new LexerException("properties processed line " + line + ": " + message);
                }
                @Override public void handleSourceChange(Source s, SourceChangeEvent event) { }
            });
            pp.addFeature(Feature.KEEPCOMMENTS);
            for (var entry : snapshot.entrySet()) {
                if (entry.getValue().isEmpty()) pp.addMacro(entry.getKey());
                else pp.addMacro(entry.getKey(), entry.getValue());
            }
            pp.addInput(new StringLexerSource(input, true));
            long count = 0;
            while (true) {
                Token token = pp.token();
                if (token == null || token.getType() == Token.EOF) break;
                if (++count > MAX_TOKENS || (long) output.length() + token.getText().length() > MAX_OUTPUT)
                    throw invalid("Preprocessed properties exceed token/output limit");
                output.append(token.getText());
            }
        } catch (LexerException | IllegalArgumentException error) {
            throw new ShaderPackException(ShaderPackException.Code.INVALID_PROPERTIES, "Property preprocessing failed: " + error.getMessage(), error);
        } catch (StackOverflowError excessiveRecursion) {
            throw invalid("Property expression or macro recursion exceeds the preprocessor stack budget");
        }
        String text = output.toString().replace(ESCAPE, "\\");
        var duplicates = new ArrayList<String>();
        var values = new LinkedHashMap<String, String>();
        Properties properties = new Properties() {
            @Override public synchronized Object put(Object key, Object value) {
                String k = key.toString(), v = value.toString();
                if (values.containsKey(k)) duplicates.add(k);
                values.put(k, v);
                return super.put(key, value);
            }
        };
        try { properties.load(new StringReader(text)); }
        catch (IllegalArgumentException error) { throw invalid("Malformed effective Java properties: " + error.getMessage()); }
        return new Result(values, duplicates, warnings, text, snapshot);
    }

    private static String prepare(String source) throws IOException {
        StringBuilder input = new StringBuilder();
        var branches = new ArrayDeque<Boolean>();
        int number = 0;
        // Iris trims and removes empty physical lines before expansion, including inside continuations.
        for (String physical : source.split("\\r\\n|\\n|\\r", -1)) {
            number++;
            String line = physical.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#")) {
                var directive = DIRECTIVE.matcher(line);
                if (!directive.matches()) { input.append('\n'); continue; }
                String command = directive.group(1);
                if (Set.of("include", "include_next", "import", "pragma", "line").contains(command))
                    throw invalid("Unsupported property directive #" + command + " at line " + number);
                if (!DIRECTIVES.contains(command)) { input.append('\n'); continue; }
                if (command.equals("if") || command.equals("elif") || command.equals("define")) {
                    int nesting = 0;
                    for (int i = 0; i < line.length(); i++) {
                        if (line.charAt(i) == '(' && ++nesting > 128) throw invalid("Property expression grouping exceeds 128 at line " + number);
                        if (line.charAt(i) == ')') nesting--;
                    }
                }
                switch (command) {
                    case "if", "ifdef", "ifndef" -> {
                        if (branches.size() >= 256) throw invalid("Property conditions exceed nesting limit at line " + number);
                        branches.push(false);
                    }
                    case "else", "elif" -> {
                        if (branches.isEmpty() || branches.peek()) throw invalid("Unexpected #" + command + " at line " + number);
                        if (command.equals("else")) { branches.pop(); branches.push(true); }
                    }
                    case "endif" -> {
                        if (branches.isEmpty()) throw invalid("Unexpected #endif at line " + number);
                        branches.pop();
                    }
                    default -> { }
                }
                // Backslash-continued directives have different semantics from Java property continuations.
                if (line.endsWith("\\")) throw invalid("Continued preprocessor directives are unsupported at line " + number);
                input.append(line);
            } else {
                // Preserve Java escapes/continuations while the C lexer expands property tokens.
                input.append(line.replace("#", "").replace("\\", ESCAPE));
            }
            input.append('\n');
        }
        if (!branches.isEmpty()) throw invalid("Unterminated property condition");
        return input.toString();
    }

    private static ShaderPackException invalid(String message) {
        return new ShaderPackException(ShaderPackException.Code.INVALID_PROPERTIES, message);
    }
}
