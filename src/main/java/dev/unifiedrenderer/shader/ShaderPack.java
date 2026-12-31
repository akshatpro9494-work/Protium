package dev.unifiedrenderer.shader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import static dev.unifiedrenderer.shader.ShaderPackException.Code.*;

/** Read-only resource boundary. ZIP entries are never extracted to disk. */
public final class ShaderPack implements AutoCloseable {
    public record Candidate(Path path, boolean readable, String diagnostic) {}
    private record Entry(Path file, ZipEntry zipEntry, long size) {}

    private final Path location;
    private final PackLimits limits;
    private final ZipFile archive;
    private final NavigableMap<String, Entry> resources;
    private final String shaderRoot;
    private boolean closed;
    /** What all who read a held pack share, or null. */
    private Shared shared;

    private static final Map<Path, Shared> HELD = new HashMap<>();

    private static final class Shared {
        final ShaderPack pack;
        final Map<Object, CompletableFuture<Object>> known = new ConcurrentHashMap<>();
        int holders;
        Shared(ShaderPack pack) { this.pack = pack; }
    }

    /** What is worked out from a pack; it must not change afterwards. */
    public interface Work<T> { T run() throws IOException; }

    /**
     * Keeps the pack in memory until it is closed: every {@link #open} of it in between gets the same files, read once, and
     * shares what {@link #once} works out.
     */
    public static AutoCloseable hold(Path path) throws IOException {
        var key = path.toAbsolutePath().normalize();
        synchronized (HELD) {
            var shared = HELD.get(key);
            if (shared == null) HELD.put(key, shared = new Shared(open(path)));
            shared.holders++;
            var held = shared;
            return () -> {
                synchronized (HELD) {
                    if (--held.holders > 0) return;
                    HELD.remove(key, held);
                    held.pack.close();
                }
            };
        }
    }

    private ShaderPack(Shared shared) {
        location = shared.pack.location;
        limits = shared.pack.limits;
        archive = null;
        resources = shared.pack.resources;
        shaderRoot = shared.pack.shaderRoot;
        this.shared = shared;
    }

    /** Works something out only once while the pack is held. */
    @SuppressWarnings("unchecked")
    public <T> T once(Object key, Work<T> work) throws IOException {
        if (shared == null) return work.run();
        var mine = new CompletableFuture<Object>();
        var earlier = shared.known.putIfAbsent(key, mine);
        if (earlier != null) {
            try { return (T) earlier.join(); }
            catch (CompletionException failure) {
                switch (failure.getCause()) {
                    case IOException cause -> throw cause;
                    case RuntimeException cause -> throw cause;
                    default -> throw failure;
                }
            }
        }
        try {
            T result = work.run();
            mine.complete(result);
            return result;
        } catch (Throwable failure) {
            mine.completeExceptionally(failure);
            throw failure;
        }
    }

    private ShaderPack(Path location, PackLimits limits, ZipFile archive,
                       NavigableMap<String, Entry> entries) throws IOException {
        this.location = location;
        this.limits = limits;
        this.archive = archive;
        Set<String> roots = new TreeSet<>();
        for (String name : entries.keySet()) {
            if (name.startsWith("shaders/")) roots.add("shaders/");
            int offset = name.indexOf("/shaders/");
            if (offset >= 0) roots.add(name.substring(0, offset + 9));
        }
        if (roots.size() != 1) {
            throw new ShaderPackException(AMBIGUOUS_ROOT,
                    "Expected one shaders/ tree, found " + roots.size() + " in " + location.getFileName());
        }
        shaderRoot = roots.iterator().next();
        TreeMap<String, Entry> selected = new TreeMap<>();
        entries.forEach((name, entry) -> {
            if (name.startsWith(shaderRoot)) selected.put(name.substring(shaderRoot.length()), entry);
        });
        resources = Collections.unmodifiableNavigableMap(selected);
    }

    public static ShaderPack open(Path path) throws IOException { return open(path, PackLimits.defaults()); }

    public static ShaderPack open(Path path, PackLimits limits) throws IOException {
        java.util.Objects.requireNonNull(path, "path");
        java.util.Objects.requireNonNull(limits, "limits");
        synchronized (HELD) {
            var held = HELD.get(path.toAbsolutePath().normalize());
            if (held != null && held.pack.limits.equals(limits)) return new ShaderPack(held);
        }
        if (Files.isSymbolicLink(path)) throw new ShaderPackException(UNSAFE_LINK, "Pack path is a symbolic link: " + path);
        Path real = path.toRealPath();
        TreeMap<String, Entry> entries = new TreeMap<>();
        long total = 0;
        int count = 0;
        if (Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
            try (var paths = Files.walk(real)) {
                var iterator = paths.iterator();
                while (iterator.hasNext()) {
                    Path current = iterator.next();
                    if (current.equals(real)) continue;
                    if (++count > limits.maxEntries()) throw limit("Directory entry count", limits.maxEntries());
                    BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attrs.isSymbolicLink() || attrs.isOther()) {
                        throw new ShaderPackException(UNSAFE_LINK, "Links and special resources are forbidden: " + current);
                    }
                    String name = validateResourcePath(real.relativize(current).toString().replace('\\', '/'));
                    if (attrs.isDirectory()) continue;
                    checkSize(attrs.size(), limits);
                    total = addTotal(total, attrs.size(), limits);
                    entries.put(name, new Entry(current, null, attrs.size()));
                }
            }
            return new ShaderPack(real, limits, null, entries);
        }
        if (!Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) {
            throw new ShaderPackException(INVALID_ARCHIVE, "Not a regular ZIP archive: " + real);
        }
        if (Files.size(real) > limits.maxArchiveBytes()) throw limit("Archive bytes", limits.maxArchiveBytes());
        preflightZip(real, limits);
        ZipFile zip = null;
        try {
            zip = new ZipFile(real.toFile(), StandardCharsets.UTF_8);
            Set<String> allNames = new TreeSet<>();
            Enumeration<? extends ZipEntry> items = zip.entries();
            while (items.hasMoreElements()) {
                ZipEntry item = items.nextElement();
                if (++count > limits.maxEntries()) throw limit("Archive entry count", limits.maxEntries());
                String rawName = item.getName();
                String name = validateResourcePath(item.isDirectory() ? rawName.substring(0, rawName.length() - 1) : rawName);
                if (!allNames.add(name)) throw new ShaderPackException(INVALID_ARCHIVE, "Duplicate ZIP path: " + name);
                if (item.isDirectory()) continue;
                checkSize(item.getSize(), limits);
                long compressed = item.getCompressedSize();
                if (compressed < 0 || (item.getSize() > 0 && compressed == 0)
                        || (compressed > 0 && item.getSize() / (double) compressed > limits.maxCompressionRatio())) {
                    throw new ShaderPackException(LIMIT_EXCEEDED, "Suspicious compression ratio: " + name);
                }
                total = addTotal(total, item.getSize(), limits);
                entries.put(name, new Entry(null, item, item.getSize()));
            }
            return new ShaderPack(real, limits, zip, entries);
        } catch (IOException | RuntimeException error) {
            if (zip != null) try { zip.close(); } catch (IOException closeError) { error.addSuppressed(closeError); }
            if (error instanceof ZipException || error instanceof IllegalArgumentException) {
                throw new ShaderPackException(INVALID_ARCHIVE, "Invalid ZIP archive: " + real.getFileName(), error);
            }
            throw error;
        }
    }

    public Path location() { return location; }
    public PackLimits limits() { return limits; }
    public String shaderRoot() { return shaderRoot; }
    public Set<String> resourceNames() { return resources.navigableKeySet(); }
    public boolean contains(String name) throws ShaderPackException { return resources.containsKey(validateResourcePath(name)); }

    public byte[] read(String name) throws IOException {
        if (closed) throw new ShaderPackException(CLOSED, "Shader pack is closed");
        name = validateResourcePath(name);
        if (shared != null) {
            var resource = name;
            // The archive has one reader at a time.
            return this.<byte[]>once(List.of("file", resource), () -> { synchronized (shared.pack) { return shared.pack.read(resource); } }).clone();
        }
        Entry entry = resources.get(name);
        if (entry == null) throw new ShaderPackException(MISSING_RESOURCE, "Missing shader resource: " + name);
        InputStream input;
        if (archive != null) {
            input = archive.getInputStream(entry.zipEntry());
        } else {
            Path resolved = entry.file().toRealPath();
            if (!resolved.startsWith(location) || !resolved.equals(entry.file())) {
                throw new ShaderPackException(UNSAFE_LINK, "Shader resource escaped its original directory: " + name);
            }
            Path cursor = entry.file();
            while (!cursor.equals(location)) {
                if (Files.isSymbolicLink(cursor)) throw new ShaderPackException(UNSAFE_LINK, "Shader resource became a link: " + name);
                cursor = cursor.getParent();
            }
            input = Files.newInputStream(entry.file(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        }
        try (input; ByteArrayOutputStream output = new ByteArrayOutputStream((int) Math.min(entry.size(), 8192))) {
            byte[] buffer = new byte[8192];
            long bytes = 0;
            CRC32 crc = new CRC32();
            int read;
            while ((read = input.read(buffer)) != -1) {
                bytes += read;
                if (bytes > limits.maxEntryBytes()) throw limit("Resource bytes", limits.maxEntryBytes());
                if (bytes > entry.size()) throw new ShaderPackException(SOURCE_CHANGED, "Resource grew after inventory: " + name);
                output.write(buffer, 0, read);
                crc.update(buffer, 0, read);
            }
            if (bytes != entry.size()) throw new ShaderPackException(SOURCE_CHANGED, "Resource length changed: " + name);
            if (entry.zipEntry() != null && crc.getValue() != entry.zipEntry().getCrc()) {
                throw new ShaderPackException(INVALID_ARCHIVE, "CRC mismatch: " + name);
            }
            return output.toByteArray();
        }
    }

    public String readText(String name) throws IOException {
        byte[] bytes = read(name);
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            return text.startsWith("\ufeff") ? text.substring(1) : text;
        } catch (CharacterCodingException error) {
            throw new ShaderPackException(INVALID_TEXT, "Shader source is not valid UTF-8: " + name, error);
        }
    }

    /** Stable across ZIP compression, timestamps and directory/ZIP storage; hashes the entire shaders/ tree. */
    public String contentHash() throws IOException { return once("hash", this::hashAll); }

    private String hashAll() throws IOException {
        MessageDigest digest = sha256();
        for (String name : resources.keySet()) {
            byte[] path = name.getBytes(StandardCharsets.UTF_8);
            byte[] content = read(name);
            digest.update(ByteBuffer.allocate(4).putInt(path.length).array());
            digest.update(path);
            digest.update(ByteBuffer.allocate(8).putLong(content.length).array());
            digest.update(sha256().digest(content));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static String hash(String content) { return HexFormat.of().formatHex(sha256().digest(content.getBytes(StandardCharsets.UTF_8))); }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static String validateResourcePath(String name) throws ShaderPackException {
        if (name == null || name.isEmpty() || name.length() > 4096 || name.startsWith("/")
                || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0 || name.chars().anyMatch(ch -> ch < 32)) {
            throw new ShaderPackException(INVALID_PATH, "Invalid shader resource path: " + name);
        }
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new ShaderPackException(INVALID_PATH, "Non-canonical shader resource path: " + name);
        }
        return name;
    }

    private static void checkSize(long size, PackLimits limits) throws ShaderPackException {
        if (size < 0 || size > limits.maxEntryBytes()) throw limit("Declared resource bytes", limits.maxEntryBytes());
    }
    private static long addTotal(long total, long size, PackLimits limits) throws ShaderPackException {
        if (size > limits.maxTotalBytes() - total) throw limit("Total uncompressed pack bytes", limits.maxTotalBytes());
        return total + size;
    }
    static ShaderPackException limit(String name, long limit) { return new ShaderPackException(LIMIT_EXCEEDED, name + " exceeds limit " + limit); }

    /** Reject excess central-directory allocation before ZipFile eagerly parses it. ZIP64/multi-disk are outside this bounded format. */
    private static void preflightZip(Path path, PackLimits limits) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            int tailLength = (int) Math.min(size, 65_557);
            ByteBuffer tail = ByteBuffer.allocate(tailLength).order(ByteOrder.LITTLE_ENDIAN);
            channel.position(size - tailLength);
            readFully(channel, tail);
            int end = -1;
            for (int cursor = tailLength - 22; cursor >= 0; cursor--) {
                if (tail.getInt(cursor) == 0x06054b50 && cursor + 22 + Short.toUnsignedInt(tail.getShort(cursor + 20)) == tailLength) {
                    end = cursor; break;
                }
            }
            if (end < 0) throw new ShaderPackException(INVALID_ARCHIVE, "ZIP end record missing or has trailing bytes");
            int entries = Short.toUnsignedInt(tail.getShort(end + 10));
            long directorySize = Integer.toUnsignedLong(tail.getInt(end + 12));
            long directoryOffset = Integer.toUnsignedLong(tail.getInt(end + 16));
            if (tail.getShort(end + 4) != 0 || tail.getShort(end + 6) != 0
                    || Short.toUnsignedInt(tail.getShort(end + 8)) != entries
                    || entries == 0xffff || directorySize == 0xffffffffL || directoryOffset == 0xffffffffL) {
                throw new ShaderPackException(INVALID_ARCHIVE, "Multi-disk and ZIP64 shader archives are unsupported; use a standard single ZIP");
            }
            if (entries > limits.maxEntries()) throw limit("Archive entry count", limits.maxEntries());
            if (directorySize > (64L << 20)) throw limit("ZIP central directory bytes", 64L << 20);
            long endOffset = size - tailLength + end;
            if (directoryOffset + directorySize != endOffset) throw new ShaderPackException(INVALID_ARCHIVE, "Inconsistent ZIP central-directory bounds");
            long cursor = directoryOffset;
            int actualEntries = 0;
            ByteBuffer header = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
            while (cursor < endOffset) {
                if (++actualEntries > limits.maxEntries()) throw limit("Actual ZIP entry count", limits.maxEntries());
                if (endOffset - cursor < 46) throw new ShaderPackException(INVALID_ARCHIVE, "Truncated ZIP central-directory header");
                channel.position(cursor);
                header.clear();
                readFully(channel, header);
                if (header.getInt(0) != 0x02014b50) throw new ShaderPackException(INVALID_ARCHIVE, "Invalid ZIP central-directory signature");
                int nameLength = Short.toUnsignedInt(header.getShort(28));
                int extraLength = Short.toUnsignedInt(header.getShort(30));
                int commentLength = Short.toUnsignedInt(header.getShort(32));
                if (nameLength == 0 || nameLength > 4096) throw new ShaderPackException(INVALID_PATH, "ZIP resource path must be 1..4096 UTF-8 bytes");
                if ((header.getShort(8) & 1) != 0 || header.getShort(34) != 0
                        || header.getInt(20) == -1 || header.getInt(24) == -1 || header.getInt(42) == -1) {
                    throw new ShaderPackException(INVALID_ARCHIVE, "Encrypted, multi-disk and ZIP64 resources are unsupported");
                }
                cursor += 46L + nameLength + extraLength + commentLength;
                if (cursor > endOffset) throw new ShaderPackException(INVALID_ARCHIVE, "ZIP metadata exceeds central-directory bounds");
            }
            if (actualEntries != entries) throw new ShaderPackException(INVALID_ARCHIVE, "ZIP entry count does not match its directory");
        }
    }

    private static void readFully(SeekableByteChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) throw new ShaderPackException(INVALID_ARCHIVE, "Truncated ZIP metadata");
        }
    }

    @Override public void close() throws IOException {
        if (!closed) { closed = true; if (archive != null) archive.close(); }
    }
}
