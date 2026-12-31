package dev.unifiedrenderer.shader.runtime;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Writes and reads what a compile produces: records and enums of this mod, texts, numbers, arrays and collections of them. Reading
 * goes through the constructors of the records, with their checks, and never makes objects of other classes.
 */
public final class PlainData {
    private static final String OURS = "dev.unifiedrenderer.";
    private static final int NULL = 0, FALSE = 1, TRUE = 2, INT = 3, LONG = 4, FLOAT = 5, DOUBLE = 6, TEXT = 7, BYTES = 8, INTS = 9, LIST = 10, SET = 11, SORTED_SET = 12,
            MAP = 13, SORTED_MAP = 14, ENUM_MAP = 15, OPTIONAL = 16, ENUM = 17, RECORD = 18;

    /** @param parts how to read each part of a record, in order */
    private record Shape(Constructor<?> constructor, Method[] parts) {}

    private static final ClassValue<Shape> SHAPES = new ClassValue<>() {
        @Override protected Shape computeValue(Class<?> type) {
            try {
                var parts = type.getRecordComponents();
                var types = new Class<?>[parts.length];
                var readers = new Method[parts.length];
                for (int i = 0; i < parts.length; i++) {
                    types[i] = parts[i].getType();
                    (readers[i] = parts[i].getAccessor()).setAccessible(true);
                }
                var constructor = type.getDeclaredConstructor(types);
                constructor.setAccessible(true);
                return new Shape(constructor, readers);
            } catch (NoSuchMethodException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    };

    private PlainData() {}

    /** Texts and classes appear once and then by their number. */
    public static final class Writer {
        private final DataOutputStream out;
        private final Map<String, Integer> texts = new HashMap<>();

        public Writer(DataOutputStream out) { this.out = out; }

        private void text(String text) throws IOException {
            var known = texts.get(text);
            if (known != null) {
                out.writeInt(known);
                return;
            }
            out.writeInt(texts.size());
            texts.put(text, texts.size());
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            out.writeInt(bytes.length);
            out.write(bytes);
        }

        private void all(int kind, Iterable<?> values, int size) throws IOException {
            out.writeByte(kind);
            out.writeInt(size);
            for (var value : values) write(value);
        }

        /** Throws for anything that cannot be read back. */
        public void write(Object value) throws IOException {
            switch (value) {
                case null -> out.writeByte(NULL);
                case Boolean on -> out.writeByte(on ? TRUE : FALSE);
                case Integer number -> { out.writeByte(INT); out.writeInt(number); }
                case Long number -> { out.writeByte(LONG); out.writeLong(number); }
                case Float number -> { out.writeByte(FLOAT); out.writeFloat(number); }
                case Double number -> { out.writeByte(DOUBLE); out.writeDouble(number); }
                case String text -> { out.writeByte(TEXT); text(text); }
                case byte[] bytes -> { out.writeByte(BYTES); out.writeInt(bytes.length); out.write(bytes); }
                case int[] numbers -> {
                    out.writeByte(INTS);
                    out.writeInt(numbers.length);
                    var bytes = java.nio.ByteBuffer.allocate(numbers.length * 4);
                    bytes.asIntBuffer().put(numbers);
                    out.write(bytes.array());
                }
                case List<?> list -> all(LIST, list, list.size());
                case Set<?> set -> all(set instanceof SortedSet<?> ? SORTED_SET : SET, set, set.size());
                case Map<?, ?> map -> {
                    var keys = map instanceof EnumMap<?, ?> && !map.isEmpty() ? ENUM_MAP : map instanceof SortedMap<?, ?> ? SORTED_MAP : MAP;
                    out.writeByte(keys);
                    out.writeInt(map.size());
                    for (var entry : map.entrySet()) {
                        write(entry.getKey());
                        write(entry.getValue());
                    }
                }
                case Optional<?> optional -> { out.writeByte(OPTIONAL); write(optional.orElse(null)); }
                case Enum<?> constant -> { out.writeByte(ENUM); text(ours(constant.getDeclaringClass())); text(constant.name()); }
                case Record record -> {
                    out.writeByte(RECORD);
                    text(ours(record.getClass()));
                    for (var part : SHAPES.get(record.getClass()).parts) {
                        try { write(part.invoke(record)); }
                        catch (ReflectiveOperationException failure) { throw new IOException("Unreadable part " + part, failure); }
                    }
                }
                default -> throw new IOException("Not plain data: " + value.getClass().getName());
            }
        }

        private static String ours(Class<?> type) throws IOException {
            // Enums and records of the game have names that stay as long as its version does.
            if (!allowed(type.getName())) throw new IOException("Not plain data: " + type.getName());
            return type.getName();
        }
    }

    private static boolean allowed(String type) { return type.startsWith(OURS) || type.startsWith("com.mojang.renderpearl.api."); }

    public static final class Reader {
        private final DataInputStream in;
        private final List<String> texts = new ArrayList<>();
        private final Map<String, Class<?>> types = new HashMap<>();

        public Reader(DataInputStream in) { this.in = in; }

        private int count() throws IOException {
            int count = in.readInt();
            if (count < 0) throw new IOException("Damaged data");
            return count;
        }

        private String text() throws IOException {
            int number = count();
            if (number < texts.size()) return texts.get(number);
            if (number != texts.size()) throw new IOException("Damaged data");
            var text = new String(in.readNBytes(count()), StandardCharsets.UTF_8);
            texts.add(text);
            return text;
        }

        private Class<?> type(boolean record) throws IOException {
            var name = text();
            var type = types.get(name);
            if (type == null) {
                if (!allowed(name)) throw new IOException("Not plain data: " + name);
                try { type = Class.forName(name, false, PlainData.class.getClassLoader()); }
                catch (ClassNotFoundException gone) { throw new IOException(gone); }
                types.put(name, type);
            }
            if (record ? !type.isRecord() : !type.isEnum()) throw new IOException("Not plain data: " + name);
            return type;
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object read() throws IOException {
            int kind = in.readByte();
            switch (kind) {
                case NULL: return null;
                case FALSE: return false;
                case TRUE: return true;
                case INT: return in.readInt();
                case LONG: return in.readLong();
                case FLOAT: return in.readFloat();
                case DOUBLE: return in.readDouble();
                case TEXT: return text();
                case BYTES: return in.readNBytes(count());
                case INTS: {
                    var numbers = new int[count()];
                    java.nio.ByteBuffer.wrap(in.readNBytes(numbers.length * 4)).asIntBuffer().get(numbers);
                    return numbers;
                }
                case LIST: {
                    int size = count();
                    var list = new ArrayList<Object>();
                    for (int i = 0; i < size; i++) list.add(read());
                    return Collections.unmodifiableList(list);
                }
                case SET, SORTED_SET: {
                    int size = count();
                    Set<Object> set = kind == SET ? new LinkedHashSet<>() : new TreeSet<>();
                    for (int i = 0; i < size; i++) set.add(read());
                    return kind == SET ? Collections.unmodifiableSet(set) : Collections.unmodifiableSortedSet((TreeSet<Object>) set);
                }
                case MAP, SORTED_MAP, ENUM_MAP: {
                    int size = count();
                    Map<Object, Object> map = kind == SORTED_MAP ? new TreeMap<>() : new LinkedHashMap<>();
                    for (int i = 0; i < size; i++) map.put(read(), read());
                    return kind == ENUM_MAP ? new EnumMap(map) : kind == SORTED_MAP ? Collections.unmodifiableSortedMap((TreeMap<Object, Object>) map) : Collections.unmodifiableMap(map);
                }
                case OPTIONAL: return Optional.ofNullable(read());
                case ENUM: return Enum.valueOf((Class) type(false), text());
                case RECORD: {
                    var shape = SHAPES.get(type(true));
                    var parts = new Object[shape.parts.length];
                    for (int i = 0; i < parts.length; i++) parts[i] = read();
                    try { return shape.constructor.newInstance(parts); }
                    catch (ReflectiveOperationException | IllegalArgumentException damaged) { throw new IOException("Damaged data", damaged); }
                }
                default: throw new IOException("Damaged data");
            }
        }
    }
}
