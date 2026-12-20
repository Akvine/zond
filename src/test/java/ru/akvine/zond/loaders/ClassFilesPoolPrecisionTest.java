package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ClassFilesPoolPrecisionTest {
    private static final String ENTRY = "demo/Model.class";

    @Test
    public void reusesOnlyIdleArchivesAndEvictsLeastRecentlyReturned(@TempDir Path root) throws IOException {
        Path first = jar(root, "first", (byte) 1);
        Path second = jar(root, "second", (byte) 2);
        try (ClassFiles.Pool pool = new ClassFiles.Pool(1)) {
            ClassFiles lease = pool.open(first);
            try (lease; ClassFiles simultaneous = pool.open(first)) {
                assertThat(simultaneous.read(ENTRY, 2)).containsExactly(1, 1);
                assertThat(lease.read(ENTRY, 1)).isNull();
                assertThat(pool.hits()).isZero();
            }
            lease.close();
            assertThatThrownBy(() -> lease.contains(ENTRY)).isInstanceOf(IllegalStateException.class);
            assertThat(pool.retained()).isOne();
            assertThat(read(pool, first)).containsExactly(1, 1);
            assertThat(pool.hits()).isOne();
            assertThat(read(pool, second)).containsExactly(2, 2);
            assertThat(pool.retained()).isOne();
            Files.delete(first);
        }
        Files.delete(second);
    }

    @Test
    public void sessionClosesOnFailureAndRestoresItsParent(@TempDir Path root) throws IOException {
        Path file = jar(root, "nested", (byte) 5);
        ClassFiles.Pool direct = ParserSession.archives();
        AtomicReference<ClassFiles.Pool> nested = new AtomicReference<>();
        ClassFiles.Pool outer = ParserSession.run(() -> {
            ClassFiles.Pool current = ParserSession.archives();
            assertThatThrownBy(() -> ParserSession.run(() -> {
                nested.set(ParserSession.archives());
                assertThat(read(nested.get(), file)).containsExactly(5, 5);
                throw new IllegalStateException("stop");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(nested.get().retained()).isZero();
            assertThat(ParserSession.archives()).isSameAs(current);
            assertThat(nested.get()).isNotSameAs(current);
            assertThat(read(current, file)).containsExactly(5, 5);
            return current;
        });
        assertThat(ParserSession.archives()).isSameAs(direct);
        assertThat(outer.retained()).isZero();
        Files.delete(file);
        jar(root, "nested", (byte) 3);
        assertThat(read(outer, file)).containsExactly(3, 3);
        assertThat(outer.retained()).isZero();
        assertThat(read(direct, file)).containsExactly(3, 3);
        assertThat(direct.retained()).isZero();
    }

    @Test
    @Timeout(15)
    public void parallelReadersDoNotShareOrCloseAnActiveLease(@TempDir Path root) throws Exception {
        Path file = jar(root, "concurrent", (byte) 11);
        try (ClassFiles.Pool pool = new ClassFiles.Pool(2);
             ExecutorService workers = Executors.newFixedThreadPool(4)) {
            List<Future<byte[]>> reads = new ArrayList<>();
            for (int i = 0; i < 128; i++) {
                reads.add(workers.submit(() -> read(pool, file)));
            }
            for (Future<byte[]> result : reads) {
                assertThat(result.get()).containsExactly(11, 11);
            }
            assertThat(pool.retained()).isOne();
            assertThat(pool.hits()).isPositive();
            try (ClassFiles lease = pool.open(file)) {
                pool.close();
                assertThat(lease.read(ENTRY, 2)).containsExactly(11, 11);
            }
            assertThat(pool.retained()).isZero();
        }
        Files.delete(file);
    }

    @Test
    public void directoriesStayLiveAndDoNotConsumeJarSlots(@TempDir Path root) throws IOException {
        Path binary = root.resolve(ENTRY);
        Files.createDirectories(binary.getParent());
        Files.write(binary, new byte[]{8, 6});
        try (ClassFiles.Pool pool = new ClassFiles.Pool(1); ClassFiles classes = pool.open(root)) {
            assertThat(classes.contains(ENTRY)).isTrue();
            assertThat(classes.read(ENTRY, Integer.MAX_VALUE)).containsExactly(8, 6);
            assertThat(classes.read(ENTRY, 1)).isNull();
            assertThat(classes.contains("../other.class")).isFalse();
            assertThat(classes.read("../other.class", 2)).isNull();
            Files.write(binary, new byte[]{4});
            assertThat(classes.read(ENTRY, 1)).containsExactly(4);
            assertThat(pool.retained()).isZero();
        }
    }

    private static Path jar(Path directory, String name, byte code) throws IOException {
        Path file = directory.resolve(name + ".jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new JarEntry(ENTRY));
            out.write(new byte[]{code, code});
            out.closeEntry();
        }
        return file;
    }

    private static byte[] read(ClassFiles.Pool pool, Path path) {
        try (ClassFiles contents = pool.open(path)) {
            return contents.read(ENTRY, 2);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
