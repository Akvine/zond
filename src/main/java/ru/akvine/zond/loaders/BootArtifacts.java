package ru.akvine.zond.loaders;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Уже собранные приложения Spring Boot как резервный источник библиотек на время сканирования. */
public final class BootArtifacts implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(BootArtifacts.class.getName());
    private static final String LIBRARIES = "BOOT-INF/lib/";
    private static final Pattern PART = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.+-]{0,159}");
    private static final Pattern DEVICE = Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])\\..*");
    private static final Pattern SNAPSHOT = Pattern.compile("(?i).*SNAPSHOT.*|.*-\\d{8}\\.\\d{6}-\\d+");
    private static final int MAX_ARCHIVES = 256;
    private static final int MAX_ENTRIES = 100_000;
    private static final int MAX_INDEXED_ENTRIES = 500_000;
    private static final int MAX_CANDIDATES = 16_384;
    private static final int MAX_COPIES = 512;
    private static final int MAX_PROPERTIES = 16 * 1024;
    private static final long MAX_APP_BYTES = 512L << 20;
    private static final long MAX_LIBRARY_BYTES = 64L << 20;
    private static final long MAX_EXPANDED_BYTES = 256L << 20;
    private static final long MAX_TEMP_BYTES = 512L << 20;

    private final Map<String, List<Archive>> libraries = new HashMap<>();
    private final Map<Coordinates, Optional<Path>> results = new HashMap<>();
    private final Set<Path> temporaryFiles = new HashSet<>();
    private long remainingBytes = MAX_TEMP_BYTES;
    private int remainingCopies = MAX_COPIES;
    private boolean closed;

    public BootArtifacts() {}

    public record Coordinates(String group, String artifact, String version) {
        private String fileName() {
            return artifact + "-" + version + ".jar";
        }

        private String metadata() {
            return "META-INF/maven/" + group + "/" + artifact + "/pom.properties";
        }

        private boolean valid() {
            return validPart(group) && validPart(artifact) && validPart(version)
                    && !SNAPSHOT.matcher(version).matches()
                    && fileName().length() <= 180 && !DEVICE.matcher(fileName()).matches();
        }

        private static boolean validPart(String value) {
            return value != null && PART.matcher(value).matches() && !value.contains("..") && !value.endsWith(".");
        }
    }

    public record Archive(Path path, Object key, long size, FileTime modified) {
        private static Archive inspect(Path path) throws IOException {
            BasicFileAttributes info = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!info.isRegularFile() || info.isOther() || info.size() <= 0 || info.size() > MAX_APP_BYTES
                    || !path.equals(path.toRealPath())) {
                return null;
            }
            return new Archive(path, info.fileKey(), info.size(), info.lastModifiedTime());
        }
    }

    /** Properties.load обычно молча заменяет предыдущее значение того же ключа. */
    public static final class MavenProperties extends Properties {
        private static final long serialVersionUID = 1L;

        @Override
        public synchronized Object put(Object key, Object value) {
            if (containsKey(key)) {
                throw new IllegalArgumentException("Повторяющееся свойство Maven");
            }
            return super.put(key, value);
        }
    }

    /** Повторный индекс не удаляет файлы, которыми уже пользуется решатель типов. */
    public synchronized void index(Collection<Path> moduleDirectories) {
        libraries.clear();
        results.clear();
        if (closed || moduleDirectories.isEmpty() || moduleDirectories.size() > 4096) {
            return;
        }
        Set<Path> archives = new HashSet<>();
        int entries = 0;
        for (Path module : moduleDirectories) {
            Path root = module.toAbsolutePath().normalize();
            for (Path directory : List.of(root.resolve("target"), root.resolve("build").resolve("libs"))) {
                if (!localDirectory(directory)) {
                    continue;
                }
                try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.jar")) {
                    for (Path path : files) {
                        if (!archives.add(path)) {
                            continue;
                        }
                        if (archives.size() > MAX_ARCHIVES) {
                            libraries.clear();
                            return;
                        }
                        entries += indexArchive(path);
                        // Неполный индекс не позволяет исключить конфликт двух копий.
                        if (entries > MAX_INDEXED_ENTRIES) {
                            libraries.clear();
                            return;
                        }
                    }
                } catch (IOException | DirectoryIteratorException | SecurityException inaccessible) {
                    // При отсутствии доступа сборка не является источником зависимостей.
                }
            }
        }
    }

    private static boolean localDirectory(Path directory) {
        try {
            return Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && directory.equals(directory.toRealPath());
        } catch (IOException | SecurityException inaccessible) {
            return false;
        }
    }

    private int indexArchive(Path path) {
        try {
            Archive archive = Archive.inspect(path);
            if (archive == null) {
                return 0;
            }
            try (ZipFile zip = new ZipFile(path.toFile())) {
                if (zip.size() > MAX_ENTRIES) {
                    return 0;
                }
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith(LIBRARIES) && name.endsWith(".jar") && name.length() <= LIBRARIES.length() + 180
                            && name.indexOf('/', LIBRARIES.length()) < 0 && !name.contains("\\")) {
                        libraries.computeIfAbsent(name.substring(LIBRARIES.length()), ignored -> new ArrayList<>())
                                .add(archive);
                        if (libraries.size() > MAX_CANDIDATES) {
                            return MAX_INDEXED_ENTRIES + 1;
                        }
                    }
                }
                return zip.size();
            }
        } catch (IOException | IllegalArgumentException | SecurityException damaged) {
            return 0;
        }
    }

    /** Открываем вложенный JAR только для запрошенных координат. Имя файла само по себе их не доказывает. */
    public synchronized Optional<Path> find(String group, String artifact, String version) {
        Coordinates coordinates = new Coordinates(group, artifact, version);
        if (closed || !coordinates.valid() || !libraries.containsKey(coordinates.fileName())) {
            return Optional.empty();
        }
        return results.computeIfAbsent(coordinates, this::resolve);
    }

    /** Уникальные координаты, подтверждённые в текущем индексе, без повторных обращений и промахов. */
    public synchronized int resolvedCount() {
        int count = 0;
        for (Optional<Path> result : results.values()) {
            if (result.isPresent()) {
                count++;
            }
        }
        return count;
    }

    private Optional<Path> resolve(Coordinates coordinates) {
        Path selected = null;
        boolean success = false;
        Set<Path> seen = new HashSet<>();
        try {
            for (Archive archive : libraries.get(coordinates.fileName())) {
                // ZipFile.getEntry не различает две одноимённые записи внутри одного архива.
                if (!seen.add(archive.path()) || !archive.equals(Archive.inspect(archive.path()))) {
                    return Optional.empty();
                }
                Path copy = copyLibrary(archive.path(), coordinates.fileName());
                try {
                    if (!matches(copy, coordinates)) {
                        continue;
                    }
                    if (selected == null) {
                        selected = copy;
                    } else if (Files.mismatch(selected, copy) != -1) {
                        return Optional.empty();
                    }
                } finally {
                    if (copy != selected) {
                        remove(copy);
                    }
                }
            }
            success = selected != null;
            return Optional.ofNullable(selected);
        } catch (IOException | IllegalArgumentException | SecurityException invalid) {
            return Optional.empty();
        } finally {
            if (!success && selected != null) {
                remove(selected);
            }
        }
    }

    private Path copyLibrary(Path archive, String name) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            ZipEntry entry = zip.getEntry(LIBRARIES + name);
            if (entry == null || entry.getSize() <= 0 || entry.getSize() > MAX_LIBRARY_BYTES
                    || entry.getSize() > remainingBytes || remainingCopies == 0) {
                throw new IOException("Недоступная или слишком большая вложенная библиотека");
            }
            remainingCopies--;
            remainingBytes -= entry.getSize();
            // Имя получено из проверенных координат. Ни один путь из ZIP не используется на диске.
            Path file = Files.createTempDirectory("zond-boot-").resolve(name);
            temporaryFiles.add(file);
            try (InputStream input = zip.getInputStream(entry);
                    OutputStream output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)) {
                CRC32 checksum = new CRC32();
                byte[] buffer = new byte[16384];
                long size = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    size += count;
                    if (size > entry.getSize()) {
                        throw new IOException("Превышен размер записи ZIP");
                    }
                    checksum.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                }
                if (size != entry.getSize() || checksum.getValue() != entry.getCrc()) {
                    throw new IOException("Повреждённая запись ZIP");
                }
                return file;
            } catch (IOException | RuntimeException error) {
                remove(file);
                throw error;
            }
        }
    }

    private static boolean matches(Path file, Coordinates coordinates) throws IOException {
        try (ZipFile library = new ZipFile(file.toFile())) {
            if (library.size() > MAX_ENTRIES) {
                return false;
            }
            String metadata = coordinates.metadata();
            ZipEntry properties = null;
            long expanded = 0;
            Enumeration<? extends ZipEntry> entries = library.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.startsWith("/") || name.contains("\\") || name.contains(":") || name.equals("..")
                        || name.startsWith("../") || name.contains("/../") || name.endsWith("/..")
                        || entry.getSize() < 0 || entry.getSize() > MAX_EXPANDED_BYTES - expanded) {
                    return false;
                }
                expanded += entry.getSize();
                if (name.equals(metadata)) {
                    if (properties != null || entry.getSize() > MAX_PROPERTIES) {
                        return false;
                    }
                    properties = entry;
                }
            }
            if (properties == null) {
                return false;
            }
            try (InputStream input = library.getInputStream(properties)) {
                byte[] bytes = input.readNBytes(MAX_PROPERTIES + 1);
                CRC32 checksum = new CRC32();
                checksum.update(bytes);
                if (bytes.length != properties.getSize() || checksum.getValue() != properties.getCrc()) {
                    return false;
                }
                Properties values = new MavenProperties();
                values.load(new ByteArrayInputStream(bytes));
                return coordinates.group().equals(values.getProperty("groupId"))
                        && coordinates.artifact().equals(values.getProperty("artifactId"))
                        && coordinates.version().equals(values.getProperty("version"));
            }
        }
    }

    private void remove(Path file) {
        try {
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.getParent());
            temporaryFiles.remove(file);
        } catch (IOException | SecurityException locked) {
            // Если библиотека ещё открыта в Windows, повторяем удаление при завершении сканирования.
            if (closed) {
                LOG.log(System.Logger.Level.WARNING, "Не удалось удалить временный JAR " + file);
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        libraries.clear();
        results.clear();
        for (Path file : List.copyOf(temporaryFiles)) {
            remove(file);
        }
    }
}
