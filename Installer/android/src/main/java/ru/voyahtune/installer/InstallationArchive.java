package ru.voyahtune.installer;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class InstallationArchive {
    private static final String[] OPERATION_FILES = {
        "report.json", "events.jsonl", "plan.json", "mode.json", "runtime-diagnostics.txt",
        "logcat.txt", "native-data.txt", "services.txt", "navigation-fonts-apply.json",
        "navigation-fonts-restore.json", "ota-diagnostics/state.json", "ota-diagnostics/state.corrupt.json",
        "ota-diagnostics/updater.log", "ota-diagnostics/updater.log.1", "ota-diagnostics/command.log"
    };
    private static final String[] SESSION_FILES = {"logs.jsonl", "session.json", "delivery-attempts.jsonl"};

    static File create(File cache, File report, File journal) throws IOException {
        File directory = new File(cache, "shared-installation-logs");
        Files.createDirectories(directory.toPath());
        File archive = File.createTempFile("VoyahTune-logs-", ".zip", directory);
        try (var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(archive.toPath())))) {
            int count = addFiles(zip, report, "operation/", OPERATION_FILES);
            count += addFiles(zip, journal, "session/", SESSION_FILES);
            if (count == 0) {
                throw new IOException("Логи этой установки недоступны.");
            }
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(archive.toPath());
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        return archive;
    }

    private static int addFiles(ZipOutputStream zip, File anchor, String prefix, String[] names) throws IOException {
        if (anchor == null) {
            return 0;
        }
        int count = 0;
        for (String name : names) {
            var source = new File(anchor.getParentFile(), name).toPath();
            if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                zip.putNextEntry(new ZipEntry(prefix + name));
                Files.copy(source, zip);
                zip.closeEntry();
                count++;
            }
        }
        return count;
    }
}
