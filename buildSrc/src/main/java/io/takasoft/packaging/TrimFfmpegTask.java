package io.takasoft.packaging;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipExtraField;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

/**
 * Copies youtubedl-android's FFmpeg library without the files that nothing in the app uses. The rest
 * is copied as it is, still compressed, so contents, links, and permissions stay the same. Times are
 * fixed, so the same input always gives the same output.
 *
 * youtubedl-android unpacks the archive again when its size changes, so an app update also removes
 * the unused files from a phone that unpacked them before.
 */
@CacheableTask
public abstract class TrimFfmpegTask extends DefaultTask {
    private static final LocalDateTime FIXED_TIME = LocalDateTime.of(2020, 1, 1, 0, 0);

    /** The published `ffmpeg` AAR. */
    @InputFiles
    @PathSensitive(PathSensitivity.NONE)
    public abstract ConfigurableFileCollection getFfmpeg();

    /** The published `library` AAR, which has Python. */
    @InputFiles
    @PathSensitive(PathSensitivity.NONE)
    public abstract ConfigurableFileCollection getLibrary();

    @OutputFile
    public abstract RegularFileProperty getTrimmed();

    @TaskAction
    public void trim() throws IOException {
        File output = getTrimmed().get().getAsFile();
        try (ZipFile ffmpeg = new ZipFile(getFfmpeg().getSingleFile());
             ZipFile library = new ZipFile(getLibrary().getSingleFile());
             ZipArchiveOutputStream out = new ZipArchiveOutputStream(output)) {
            for (ZipArchiveEntry entry : Collections.list(ffmpeg.getEntriesInPhysicalOrder())) {
                if (!entry.getName().endsWith("/" + NativePackage.FFMPEG)) {
                    out.addRawArchiveEntry(entry, ffmpeg.getRawInputStream(entry));
                    continue;
                }
                String folder = entry.getName().substring(0, entry.getName().lastIndexOf('/') + 1);
                byte[] archive = NativePackage.read(ffmpeg, entry);
                NativePackage all = new NativePackage(archive);
                NativePackage python = new NativePackage(NativePackage.read(library, library.getEntry(folder + NativePackage.PYTHON)));
                Set<String> used = all.used(python, programs(ffmpeg, folder, NativePackage.FFMPEG_PROGRAMS),
                    programs(library, folder, NativePackage.PYTHON_PROGRAMS));
                NativePackage.refuseWebcamFiles(used, folder);
                byte[] smaller = only(used, archive);
                getLogger().info("{} keeps {} of {} entries, {} of {} bytes", entry.getName(), used.size(),
                    all.entries().size(), smaller.length, archive.length);

                // Stored without compression, because its contents are compressed already.
                ZipArchiveEntry copy = new ZipArchiveEntry(entry.getName());
                CRC32 checksum = new CRC32();
                checksum.update(smaller);
                copy.setTimeLocal(FIXED_TIME);
                copy.setMethod(ZipArchiveEntry.STORED);
                copy.setSize(smaller.length);
                copy.setCrc(checksum.getValue());
                out.putArchiveEntry(copy);
                out.write(smaller);
                out.closeArchiveEntry();
            }
        }
    }

    private static List<byte[]> programs(ZipFile zip, String folder, List<String> names) throws IOException {
        List<byte[]> programs = new ArrayList<>();
        for (String name : names) programs.add(NativePackage.read(zip, zip.getEntry(folder + name)));
        return programs;
    }

    private static byte[] only(Set<String> names, byte[] archive) throws IOException {
        SeekableInMemoryByteChannel result = new SeekableInMemoryByteChannel();
        try (ZipFile zip = new ZipFile(new SeekableInMemoryByteChannel(archive));
             ZipArchiveOutputStream out = new ZipArchiveOutputStream(result)) {
            for (ZipArchiveEntry entry : Collections.list(zip.getEntriesInPhysicalOrder())) {
                if (!names.contains(entry.getName())) continue;
                // Zip times depend on the computer's time zone, and nothing reads them on the phone.
                InputStream content = zip.getRawInputStream(entry);
                entry.setExtraFields(new ZipExtraField[0]);
                entry.setTimeLocal(FIXED_TIME);
                out.addRawArchiveEntry(entry, content);
            }
        }
        return Arrays.copyOf(result.array(), Math.toIntExact(result.size()));
    }
}
