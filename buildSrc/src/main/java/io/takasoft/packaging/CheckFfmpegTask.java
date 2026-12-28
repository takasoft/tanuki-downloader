package io.takasoft.packaging;

import groovy.json.JsonSlurper;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/**
 * Looks into the finished APKs, so a library update can't quietly bring unused files back or leave
 * out one that FFmpeg needs.
 */
@DisableCachingByDefault(because = "It only reads files")
public abstract class CheckFfmpegTask extends DefaultTask {
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getApks();

    @TaskAction
    public void check() throws IOException {
        File folder = getApks().get().getAsFile();
        // The Android plugin lists the APKs of this build. Older ones can still be in the folder.
        Map<?, ?> metadata = (Map<?, ?>) new JsonSlurper().parse(new File(folder, "output-metadata.json"));
        List<?> elements = (List<?>) metadata.get("elements");
        if (elements.isEmpty()) throw new GradleException("The build made no APK");
        for (Object element : elements) check(new File(folder, (String) ((Map<?, ?>) element).get("outputFile")));
    }

    private void check(File apk) throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            int packages = 0;
            for (ZipArchiveEntry entry : Collections.list(zip.getEntries())) {
                if (!entry.getName().endsWith("/" + NativePackage.FFMPEG)) continue;
                packages++;
                String folder = entry.getName().substring(0, entry.getName().lastIndexOf('/') + 1);
                NativePackage ffmpeg = new NativePackage(NativePackage.read(zip, entry));
                NativePackage python = new NativePackage(NativePackage.read(zip, zip.getEntry(folder + NativePackage.PYTHON)));
                Set<String> entries = ffmpeg.entries();
                NativePackage.refuseWebcamFiles(entries, apk.getName());
                entries.removeAll(ffmpeg.used(python, programs(zip, folder, NativePackage.FFMPEG_PROGRAMS),
                    programs(zip, folder, NativePackage.PYTHON_PROGRAMS)));
                if (!entries.isEmpty()) throw new GradleException(apk.getName() + " contains unused FFmpeg files: " + entries);
            }
            if (packages == 0) throw new GradleException(apk.getName() + " has no FFmpeg package");
        }
    }

    private static List<byte[]> programs(ZipFile zip, String folder, List<String> names) throws IOException {
        List<byte[]> programs = new ArrayList<>();
        for (String name : names) programs.add(NativePackage.read(zip, zip.getEntry(folder + name)));
        return programs;
    }
}
