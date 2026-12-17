package ru.akvine.zond.loaders;

import org.springframework.util.FileSystemUtils;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Временные файлы одного коммита, без переключения ветки и изменения индекса.
 * Читаем сами объекты, поэтому фильтры checkout и атрибут export-ignore не меняют исходники.
 */
public final class GitSnapshot implements AutoCloseable {
    private static final Pattern OBJECT_ID = Pattern.compile("[0-9a-f]{40}(?:[0-9a-f]{24})?");
    private static final int BUFFER_SIZE = 64 * 1024;
    private final Path root;
    private boolean closed;

    private GitSnapshot(Path root) {
        this.root = root;
    }

    public Path root() {
        return root;
    }

    public static GitSnapshot open(Path directory, String commit) {
        return open(directory, commit, file -> true);
    }

    /** В фильтр передаётся путь относительно выбранного каталога, в том числе для модуля проекта. */
    public static GitSnapshot open(Path directory, String commit, Predicate<Path> include) {
        try {
            GitSnapshot snapshot = new GitSnapshot(Files.createTempDirectory("zond-git-").toAbsolutePath().normalize());
            try {
                snapshot.copyTree(directory, commit, include);
                return snapshot;
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    snapshot.close();
                } catch (UncheckedIOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Не удалось прочитать снимок Git для " + directory
                    + " (" + failure.getMessage() + ")", failure);
        }
    }

    public void copyTree(Path directory, String commit, Predicate<Path> include) throws IOException {
        if (!OBJECT_ID.matcher(commit).matches()) {
            throw new IllegalArgumentException("Для снимка нужен полный идентификатор коммита Git");
        }
        // Один процесс читает дерево, другой отдаёт содержимое выбранных файлов по их хешам.
        // В памяти остаются только имена каталогов, текущая запись дерева и буфер копирования.
        try (GitProcess tree = new GitProcess(directory, "ls-tree", "-r", "-z", commit, "--", ".");
             GitProcess blobs = new GitProcess(directory, "cat-file", "--batch");
             InputStream entries = new BufferedInputStream(tree.process.getInputStream());
             InputStream contents = new BufferedInputStream(blobs.process.getInputStream())) {
            Set<String> directories = new HashSet<>();
            byte[] buffer = new byte[BUFFER_SIZE];
            try (OutputStream requests = blobs.process.getOutputStream()) {
                String entry;
                while ((entry = readField(entries, 0)) != null) {
                    if (!entry.startsWith("100644 blob ") && !entry.startsWith("100755 blob ")) {
                        // Ссылки и подмодули не должны давать доступ к файлам за пределами снимка.
                        continue;
                    }
                    int separator = entry.indexOf('\t');
                    if (separator < 0) {
                        throw new IOException("Некорректная запись дерева Git");
                    }
                    Path relative = relativePath(entry.substring(separator + 1));
                    if (include.test(relative)) {
                        Path destination = createParents(relative, directories);
                        String id = entry.substring("100644 blob ".length(), separator);
                        copyBlob(id, requests, contents, destination, buffer);
                    }
                }
            }
            tree.checkExit();
            blobs.checkExit();
        }
    }

    public static Path relativePath(String name) throws IOException {
        Path path = Path.of(name);
        if (name.isEmpty() || name.contains("\\") || path.getRoot() != null
                || !name.equals(path.toString().replace('\\', '/'))) {
            throw new IOException("Недопустимый путь в дереве Git " + name);
        }
        for (Path part : path) {
            String segment = part.toString();
            if (segment.equals(".") || segment.equals("..") || segment.equalsIgnoreCase(".git")) {
                throw new IOException("Недопустимый путь в дереве Git " + name);
            }
        }
        return path;
    }

    public Path createParents(Path relative, Set<String> directories) throws IOException {
        if (closed || relative.getRoot() != null || relative.startsWith("..")
                || !relative.normalize().equals(relative)) {
            throw new IOException("Недопустимый путь для записи в снимок Git");
        }
        Path current = root;
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            current = current.resolve(relative.getName(i));
            // Сравниваем исходное написание. Если ФС не различает два имени, создание прервётся.
            if (directories.add(current.toString())) {
                Files.createDirectory(current);
            }
        }
        return current.resolve(relative.getFileName());
    }

    public static void copyBlob(String id, OutputStream requests, InputStream contents, Path destination,
                                byte[] buffer) throws IOException {
        if (!OBJECT_ID.matcher(id).matches()) {
            throw new IOException("Некорректный идентификатор файла Git");
        }
        requests.write((id + "\n").getBytes(StandardCharsets.US_ASCII));
        requests.flush();
        String header = readField(contents, '\n');
        String prefix = id + " blob ";
        if (header == null || !header.startsWith(prefix)) {
            throw new IOException("Git не вернул содержимое файла " + destination.getFileName());
        }
        long remaining = Long.parseLong(header.substring(prefix.length()));
        if (remaining < 0 || buffer.length == 0) {
            throw new IOException("Некорректный размер при чтении файла Git");
        }
        try (OutputStream file = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW)) {
            while (remaining > 0) {
                int count = contents.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (count < 0) {
                    throw new EOFException("Git вернул неполное содержимое файла " + destination.getFileName());
                }
                file.write(buffer, 0, count);
                remaining -= count;
            }
        }
        if (contents.read() != '\n') {
            throw new IOException("Нарушена граница объектов Git");
        }
    }

    public static String readField(InputStream input, int delimiter) throws IOException {
        ByteArrayOutputStream field = new ByteArrayOutputStream(128);
        int next;
        while ((next = input.read()) != delimiter) {
            if (next < 0 && field.size() == 0) {
                return null;
            }
            if (next < 0 || field.size() >= BUFFER_SIZE) {
                throw new IOException("Повреждён заголовок объекта Git");
            }
            field.write(next);
        }
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(field.toByteArray())).toString();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        try {
            FileSystemUtils.deleteRecursively(root);
            closed = true;
        } catch (IOException failure) {
            throw new UncheckedIOException("Не удалось удалить временный снимок Git " + root, failure);
        }
    }

    public static final class GitProcess implements AutoCloseable {
        private final Process process;

        public GitProcess(Path directory, String... arguments) throws IOException {
            process = GitCommand.command(directory, arguments).start();
            // Тайм-аут распространяется на чтение из канала и на ожидание завершения процесса.
            process.onExit().orTimeout(5, TimeUnit.MINUTES).exceptionally(failure -> process.destroyForcibly());
        }

        public void checkExit() throws IOException {
            try {
                if (process.waitFor() != 0) {
                    throw new IOException("Git не смог прочитать дерево коммита");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Чтение снимка Git прервано", interrupted);
            }
        }

        @Override
        public void close() {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
