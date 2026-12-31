package ru.akvine.zond.rules.support.javaapi;

import org.springframework.asm.ClassReader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Локальные описания публичного API из JDK, используемые компилятором для --release.
 * Открываем архив только при наличии модуля с явно заданной более ранней версией.
 */
public final class ReleaseArchive implements AutoCloseable {
    private final Path file;
    private final Map<Integer, ReleaseSymbols> versions = new HashMap<>();
    private boolean unavailable;
    private ZipFile archive;

    public ReleaseArchive() {
        this(Path.of(System.getProperty("java.home"), "lib", "ct.sym"));
    }

    public ReleaseArchive(Path path) {
        this.file = path;
    }

    public ReleaseSymbols symbols(int release) {
        if (unavailable || release < 8 || release >= Runtime.version().feature() || release >= Character.MAX_RADIX) {
            return null;
        }
        if (!versions.containsKey(release)) {
            versions.put(release, read(release));
        }
        return versions.get(release);
    }

    public ReleaseSymbols read(int release) {
        try {
            if (archive == null) {
                if (!Files.isRegularFile(file)) {
                    unavailable = true;
                    return null;
                }
                archive = new ZipFile(file.toFile());
            }
            char version = Character.toUpperCase(Character.forDigit(release, Character.MAX_RADIX));
            Map<String, String> indexes = new HashMap<>();
            Enumeration<? extends ZipEntry> entries = archive.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                int group = name.indexOf('/');
                if (group < 1 || name.lastIndexOf(version, group - 1) < 0 || !name.endsWith(".sig")) {
                    continue;
                }
                int module = name.indexOf('/', group + 1);
                if (module > group && name.startsWith("java.", group + 1)) {
                    String internal = name.substring(module + 1, name.length() - 4);
                    indexes.put(internal, name);
                }
            }
            if (!indexes.containsKey("java/lang/Object") || !indexes.containsKey("java/lang/String")
                    || !indexes.containsKey("java/util/List")) {
                return null;
            }
            return new ReleaseSymbols(this, release, indexes);
        } catch (IOException | SecurityException inaccessible) {
            unavailable = true;
            return null;
        }
    }

    public ClassReader reader(String path) throws IOException {
        ZipEntry entry = archive.getEntry(path);
        if (entry == null) {
            throw new IOException("Запись с сигнатурами JDK недоступна");
        }
        try (InputStream input = archive.getInputStream(entry)) {
            return new ClassReader(input);
        }
    }

    @Override
    public void close() {
        versions.clear();
        if (archive != null) {
            try {
                archive.close();
            } catch (IOException failure) {
                unavailable = true;
            }
            archive = null;
        }
    }
}
