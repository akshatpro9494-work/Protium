package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.compiler.LegacyShaderTranslator.UniformMember;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Follows the uniforms of a program from draw to draw, and knows which of its versions with uniforms built in may draw.
 *
 * <p>A version fits only while each value built into it equals the value of the draw, bit by bit. A value that has not
 * changed for a while is worth building in. One that ends a version has to stay the same much longer before it is
 * built in again, so nothing that keeps moving costs one version after another: the driver works on each of them for seconds
 * in the background, and the frame needs the processor.
 *
 * @param <V> what stands for a version
 */
final class SettledUniforms<V> {
    private static final int LONGER = 64, LONGEST = 1 << 20;

    /** A uniform by its place in the block; {@code first} is its first word in {@link #values}. */
    private record Member(String name, int offset, int words, int first) {}

    /**
     * Values worth building in.
     *
     * @param block a copy of the uniform block with the values
     */
    record Request(Set<String> names, byte[] block, boolean[] built, int[] values) {}

    /** @param values the words of all members, valid where {@code built} */
    private static final class Version<V> {
        final V version;
        final boolean[] built;
        final int[] values;
        long lastUsed;
        Version(V version, Request request, long lastUsed) {
            this.version = version;
            this.built = request.built();
            this.values = request.values();
            this.lastUsed = lastUsed;
        }
    }

    private final int between, kept;
    private final Member[] members;
    private final int[] values;
    /** The draw that last changed each value, and for how many draws it has to stay the same. */
    private final long[] since;
    private final int[] patience;
    private final List<Version<V>> versions = new ArrayList<>();
    private Version<V> selected;
    private long draws, lastRequest;

    /**
     * All in draws of the program.
     *
     * @param settled how long a value has to stay the same at first
     * @param between the least time between two requests
     * @param kept    how many versions to keep
     */
    SettledUniforms(List<UniformMember> block, int settled, int between, int kept) {
        this.between = between;
        this.kept = kept;
        members = new Member[block.size()];
        int words = 0;
        for (int i = 0; i < members.length; i++) {
            var member = block.get(i);
            members[i] = new Member(member.name(), member.offset(), member.size() / 4, words);
            words += member.size() / 4;
        }
        values = new int[words];
        since = new long[members.length];
        patience = new int[members.length];
        Arrays.fill(patience, settled);
        lastRequest = -between;
    }

    /** The version that may draw with the uniform block {@code uniforms}, or null. */
    V select(byte[] uniforms) {
        draws++;
        boolean changed = false;
        for (int i = 0; i < members.length; i++) {
            var member = members[i];
            boolean same = true;
            for (int word = 0; word < member.words(); word++) {
                int value = word(uniforms, member.offset() + word * 4);
                if (values[member.first() + word] == value) continue;
                values[member.first() + word] = value;
                same = false;
            }
            if (same) continue;
            since[i] = draws;
            changed = true;
            if (selected != null && selected.built[i]) patience[i] = Math.min(patience[i] * LONGER, LONGEST);
        }
        if (changed) selected = find();
        if (selected == null) return null;
        selected.lastUsed = draws;
        return selected.version;
    }

    private static int word(byte[] bytes, int at) {
        return bytes[at] & 255 | (bytes[at + 1] & 255) << 8 | (bytes[at + 2] & 255) << 16 | bytes[at + 3] << 24;
    }

    /** The version with the most values built in that all hold now. */
    private Version<V> find() {
        Version<V> best = null;
        int most = 0;
        for (var version : versions) {
            int count = 0;
            for (int i = 0; i < members.length && count >= 0; i++) {
                if (!version.built[i]) continue;
                int first = members[i].first(), end = first + members[i].words();
                count = Arrays.equals(values, first, end, version.values, first, end) ? count + 1 : -1;
            }
            if (count > most) {
                best = version;
                most = count;
            }
        }
        return best;
    }

    /** All values that have settled, when it is time and the version that draws lacks one of them; otherwise null. */
    Request request(byte[] uniforms) {
        if (draws - lastRequest < between || !moreSettled()) return null;
        lastRequest = draws;
        var built = new boolean[members.length];
        var names = new HashSet<String>();
        for (int i = 0; i < members.length; i++) {
            if (draws - since[i] < patience[i]) continue;
            built[i] = true;
            names.add(members[i].name());
        }
        return new Request(names, uniforms.clone(), built, values.clone());
    }

    private boolean moreSettled() {
        for (int i = 0; i < members.length; i++)
            if (draws - since[i] >= patience[i] && (selected == null || !selected.built[i])) return true;
        return false;
    }

    /** Adds the version made for {@code request}. @return the version it displaces, or null */
    V add(Request request, V version) {
        Version<V> oldest = null;
        if (versions.size() == kept) {
            oldest = versions.getFirst();
            for (var candidate : versions) if (candidate.lastUsed < oldest.lastUsed) oldest = candidate;
            versions.remove(oldest);
        }
        versions.add(new Version<>(version, request, draws));
        selected = find();
        return oldest == null ? null : oldest.version;
    }

    List<V> versions() { return versions.stream().map(version -> version.version).toList(); }
}
