package io.takasoft.packaging;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** The parts of an Android program or library that say which other libraries it loads. */
final class ElfFile {
    private static final int PT_LOAD = 1;
    private static final int PT_DYNAMIC = 2;
    private static final int DT_NEEDED = 1;
    private static final int DT_STRTAB = 5;

    private final ByteBuffer data;
    private final boolean wide;

    private ElfFile(byte[] bytes) {
        data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        wide = bytes[4] == 2;
    }

    static boolean isElf(byte[] bytes) {
        return bytes.length > 64 && bytes[0] == 0x7f && bytes[1] == 'E' && bytes[2] == 'L' && bytes[3] == 'F';
    }

    /** The libraries that Android loads together with this file, by name. */
    static List<String> needed(byte[] bytes) {
        return isElf(bytes) ? new ElfFile(bytes).needed() : List.of();
    }

    /**
     * Every library name in the file's text. A file that loads a library later, with `dlopen`, has to
     * name it, and that name is not in the list of needed libraries.
     */
    static Set<String> mentioned(byte[] bytes) {
        Set<String> names = new LinkedHashSet<>();
        int start = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] != 0) continue;
            if (i - start > 3 && i - start < 128) {
                String text = new String(bytes, start, i - start, StandardCharsets.ISO_8859_1);
                if (text.contains(".so")) names.add(text.substring(text.lastIndexOf('/') + 1));
            }
            start = i + 1;
        }
        return names;
    }

    private List<String> needed() {
        long headers = wide ? data.getLong(32) : word(28);
        int size = Short.toUnsignedInt(data.getShort(wide ? 54 : 42));
        int count = Short.toUnsignedInt(data.getShort(wide ? 56 : 44));
        List<long[]> loads = new ArrayList<>();
        long dynamic = -1;
        long dynamicSize = 0;
        for (int i = 0; i < count; i++) {
            int at = Math.toIntExact(headers + (long) i * size);
            int type = data.getInt(at);
            long offset = wide ? data.getLong(at + 8) : word(at + 4);
            long address = wide ? data.getLong(at + 16) : word(at + 8);
            long length = wide ? data.getLong(at + 32) : word(at + 16);
            if (type == PT_LOAD) loads.add(new long[] {address, offset, length});
            if (type == PT_DYNAMIC) {
                dynamic = offset;
                dynamicSize = length;
            }
        }
        List<Long> names = new ArrayList<>();
        long strings = -1;
        int entry = wide ? 16 : 8;
        for (long at = dynamic; dynamic >= 0 && at < dynamic + dynamicSize; at += entry) {
            int position = Math.toIntExact(at);
            long tag = wide ? data.getLong(position) : word(position);
            long value = wide ? data.getLong(position + 8) : word(position + 4);
            if (tag == 0) break;
            if (tag == DT_NEEDED) names.add(value);
            if (tag == DT_STRTAB) strings = value;
        }
        List<String> result = new ArrayList<>();
        for (long name : names) result.add(text(fileOffset(loads, strings) + name));
        return result;
    }

    private long fileOffset(List<long[]> loads, long address) {
        for (long[] load : loads) {
            if (address >= load[0] && address < load[0] + load[2]) return address - load[0] + load[1];
        }
        throw new IllegalArgumentException("The file has no text table");
    }

    private String text(long offset) {
        int start = Math.toIntExact(offset);
        int end = start;
        while (data.get(end) != 0) end++;
        return new String(data.array(), start, end - start, StandardCharsets.UTF_8);
    }

    private long word(int at) {
        return Integer.toUnsignedLong(data.getInt(at));
    }
}
