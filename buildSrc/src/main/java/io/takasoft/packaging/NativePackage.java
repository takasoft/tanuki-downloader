package io.takasoft.packaging;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.gradle.api.GradleException;

/**
 * One of the archives that youtubedl-android packs as `lib<name>.zip.so` and unpacks on first start,
 * read into memory. Libraries are all in `usr/lib`, some of them under several names through links.
 */
final class NativePackage {
    /** The programs that are started from outside the archives, by the package they use. */
    static final List<String> FFMPEG_PROGRAMS = List.of("libffmpeg.so", "libffprobe.so");
    static final List<String> PYTHON_PROGRAMS = List.of("libpython.so", "libqjs.so");
    static final String FFMPEG = "libffmpeg.zip.so";
    static final String PYTHON = "libpython.zip.so";

    private static final String LIBRARIES = "usr/lib/";
    /** Part of every Android version, so no package has to bring them. */
    private static final Set<String> SYSTEM = Set.of("libc.so", "libdl.so", "libm.so");

    private final Map<String, byte[]> files = new LinkedHashMap<>();
    private final Map<String, String> links = new LinkedHashMap<>();
    private final Set<String> folders = new LinkedHashSet<>();

    NativePackage(byte[] archive) throws IOException {
        try (ZipFile zip = new ZipFile(new SeekableInMemoryByteChannel(archive))) {
            for (Enumeration<ZipArchiveEntry> all = zip.getEntries(); all.hasMoreElements(); ) {
                ZipArchiveEntry entry = all.nextElement();
                if (entry.isDirectory()) {
                    folders.add(entry.getName());
                    continue;
                }
                byte[] content = read(zip, entry);
                if (entry.isUnixSymlink()) links.put(entry.getName(), new String(content, StandardCharsets.UTF_8));
                else files.put(entry.getName(), content);
            }
        }
    }

    static byte[] read(ZipFile zip, ZipArchiveEntry entry) throws IOException {
        if (entry == null) throw new GradleException("A native file is missing");
        try (InputStream input = zip.getInputStream(entry)) {
            return input.readAllBytes();
        }
    }

    Set<String> entries() {
        Set<String> all = new TreeSet<>(files.keySet());
        all.addAll(links.keySet());
        all.addAll(folders);
        return all;
    }

    /**
     * The entries of this FFmpeg package that something uses: every library that FFmpeg, FFprobe, or
     * a Python program or module needs, directly or through another library, with the links that lead
     * to it. A library whose name a used one mentions counts too, because it may be loaded later.
     * Fails when something needs a library that no package and no Android version has.
     */
    Set<String> used(NativePackage python, Collection<byte[]> ffmpegPrograms, Collection<byte[]> pythonPrograms) {
        Set<String> used = new TreeSet<>();
        Set<String> missing = new TreeSet<>();
        List<byte[]> pythonFiles = new ArrayList<>(python.files.values());
        pythonFiles.addAll(pythonPrograms);
        for (byte[] file : pythonFiles) {
            for (String name : ElfFile.needed(file)) {
                if (!python.has(name) && !SYSTEM.contains(name) && !add(name, used)) missing.add(name);
            }
        }
        Deque<byte[]> open = new ArrayDeque<>(ffmpegPrograms);
        used.stream().filter(files::containsKey).map(files::get).forEach(open::add);
        while (!open.isEmpty()) {
            byte[] file = open.remove();
            Set<String> before = new TreeSet<>(used);
            for (String name : ElfFile.needed(file)) {
                if (!add(name, used) && !python.has(name) && !SYSTEM.contains(name)) missing.add(name);
            }
            ElfFile.mentioned(file).forEach(name -> add(name, used));
            for (String name : used) if (!before.contains(name) && files.containsKey(name)) open.add(files.get(name));
        }
        if (!missing.isEmpty()) throw new GradleException("The FFmpeg or Python package needs " + missing + ", which nothing provides");
        for (String name : List.copyOf(used)) {
            for (int slash = name.lastIndexOf('/'); slash > 0; slash = name.lastIndexOf('/', slash - 1)) {
                if (folders.contains(name.substring(0, slash + 1))) used.add(name.substring(0, slash + 1));
            }
        }
        return used;
    }

    private boolean has(String library) {
        return files.containsKey(LIBRARIES + library) || links.containsKey(LIBRARIES + library);
    }

    /** Adds a library and the links on the way to it. Returns whether this package has it. */
    private boolean add(String library, Set<String> used) {
        if (!has(library)) return false;
        String name = LIBRARIES + library;
        while (links.containsKey(name)) {
            used.add(name);
            name = LIBRARIES + links.get(name);
        }
        if (!files.containsKey(name)) throw new GradleException("The link " + library + " leads to " + name + ", which is missing");
        used.add(name);
        return true;
    }

    /** Webcam support, with two helper programs that are under GPL version 2 only. It must never ship. */
    static void refuseWebcamFiles(Set<String> entries, String where) {
        List<String> found = entries.stream().filter(name -> name.contains("v4l") || name.contains("ov51")).toList();
        if (!found.isEmpty()) throw new GradleException(where + " contains v4l-utils files: " + found);
    }
}
