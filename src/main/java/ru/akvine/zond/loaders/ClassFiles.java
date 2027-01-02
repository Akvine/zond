package ru.akvine.zond.loaders;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/** Одинаковое чтение классов из JAR и из каталога сборки без загрузки классов в JVM. */
public final class ClassFiles implements AutoCloseable {
    /** По одному свободному дескриптору на путь. Обращения к разным архивам не блокируют чтение. */
    public static final class Pool implements AutoCloseable {
        private final LinkedHashMap<Path, JarFile> idle = new LinkedHashMap<>();
        private final int limit;
        private boolean closed;
        private long hits;

        public Pool(int limit) {
            if (limit < 0) {
                throw new IllegalArgumentException("Число архивов должно быть неотрицательным");
            }
            this.limit = limit;
        }

        public ClassFiles open(Path path) throws IOException {
            return new ClassFiles(path, limit == 0 ? null : this);
        }

        public synchronized int retained() {
            return idle.size();
        }

        public synchronized long hits() {
            return hits;
        }

        private synchronized JarFile borrow(Path path) {
            JarFile previous = idle.remove(path);
            if (previous != null) {
                hits++;
            }
            return previous;
        }

        private void release(Path path, JarFile jar) throws IOException {
            JarFile discard = jar;
            synchronized (this) {
                if (!closed && idle.putIfAbsent(path, jar) == null) {
                    if (idle.size() <= limit) {
                        return;
                    }
                    discard = idle.pollFirstEntry().getValue();
                }
            }
            discard.close();
        }

        @Override
        public void close() throws IOException {
            List<JarFile> pending;
            synchronized (this) {
                closed = true;
                pending = List.copyOf(idle.values());
                idle.clear();
            }
            IOException failure = null;
            for (JarFile file : pending) {
                try {
                    file.close();
                } catch (IOException error) {
                    if (failure == null) {
                        failure = error;
                    } else {
                        failure.addSuppressed(error);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    private final Path root;
    private final Pool pool;
    private boolean closed;
    private final JarFile jar;

    public ClassFiles(Path path) throws IOException {
        this(path, null);
    }

    private ClassFiles(Path path, Pool pool) throws IOException {
        this.pool = pool;
        root = path.toAbsolutePath().normalize();
        JarFile borrowed = pool == null ? null : pool.borrow(root);
        if (borrowed != null) {
            jar = borrowed;
        } else {
            jar = Files.isDirectory(root) ? null : new JarFile(root.toFile(), false);
        }
    }

    public void forEachClass(Consumer<String> consume) throws IOException {
        checkOpen();
        if (jar != null) {
            jar.stream().map(JarEntry::getName).filter(ClassFiles::className).forEach(consume);
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.filter(path -> path.getFileName().toString().endsWith(".class"))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .map(path -> root.relativize(path).toString().replace('\\', '/'))
                    .filter(ClassFiles::className)
                    .forEach(consume);
        }
    }

    public boolean contains(String name) {
        checkOpen();
        if (!className(name)) {
            return false;
        }
        if (jar != null) {
            return jar.getJarEntry(name) != null;
        }
        Path path = root.resolve(name).normalize();
        return path.startsWith(root) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    public boolean versioned(String name) {
        checkOpen();
        if (jar != null && jar.isMultiRelease()) {
            for (int release = 9; release <= Runtime.version().feature(); release++) {
                if (jar.getJarEntry("META-INF/versions/" + release + "/" + name) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final String CONFIGURATION = "META-INF/spring-configuration-metadata.json";
    private static final String ADDITIONAL = "META-INF/additional-spring-configuration-metadata.json";

    public boolean hasSpringMetadata() {
        checkOpen();
        if (jar != null) {
            return jar.getJarEntry(CONFIGURATION) != null || jar.getJarEntry(ADDITIONAL) != null;
        }
        return Files.isDirectory(root.resolve("META-INF"), LinkOption.NOFOLLOW_LINKS)
                && (Files.isRegularFile(root.resolve(CONFIGURATION), LinkOption.NOFOLLOW_LINKS)
                || Files.isRegularFile(root.resolve(ADDITIONAL), LinkOption.NOFOLLOW_LINKS));
    }

    public byte[] springMetadata(boolean additional) throws IOException {
        checkOpen();
        if (jar == null && !Files.isDirectory(root.resolve("META-INF"), LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return readEntry(additional ? ADDITIONAL : CONFIGURATION, 2 * 1024 * 1024);
    }

    public byte[] manifest() throws IOException {
        checkOpen();
        return jar == null ? null : readEntry(JarFile.MANIFEST_NAME, 128 * 1024);
    }

    public byte[] read(String name, int maximum) throws IOException {
        checkOpen();
        if (!className(name)) {
            return null;
        }
        return readEntry(name, maximum);
    }

    private byte[] readEntry(String name, int maximum) throws IOException {
        if (jar != null) {
            JarEntry entry = jar.getJarEntry(name);
            if (entry == null || entry.getSize() < 0 || entry.getSize() > maximum) {
                return null;
            }
            try (InputStream input = jar.getInputStream(entry)) {
                return readExact(input, (int) entry.getSize());
            }
        }
        Path path = root.resolve(name).normalize();
        if (!path.startsWith(root) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        long size = Files.size(path);
        if (size > maximum) {
            return null;
        }
        try (InputStream input = Files.newInputStream(path)) {
            return readExact(input, (int) size);
        }
    }

    private static byte[] readExact(InputStream input, int size) throws IOException {
        byte[] bytes = new byte[size];
        int count = input.readNBytes(bytes, 0, size);
        return count == size && input.read() == -1 ? bytes : null;
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("Доступ к архиву уже завершён");
        }
    }

    private static boolean className(String name) {
        return name.endsWith(".class") && !name.startsWith("META-INF/") && !name.contains("..")
                && !name.contains("\\") && !name.startsWith("/") && !name.contains(":");
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        if (jar == null) {
            return;
        }
        if (pool == null) {
            jar.close();
        } else {
            pool.release(root, jar);
        }
    }
}
