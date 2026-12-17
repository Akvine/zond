package ru.akvine.zond.loaders;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Запуск Git в выбранном проекте, независимо от репозитория процесса, запустившего Zond. */
public final class GitCommand {
    private static final long TIMEOUT_SECONDS = 60;

    private GitCommand() {
    }

    public static ProcessBuilder command(Path directory, String... arguments) {
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.quotepath=off", "--no-pager"));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        Map<String, String> environment = builder.environment();
        for (String name : List.of("GIT_DIR", "GIT_WORK_TREE", "GIT_COMMON_DIR", "GIT_INDEX_FILE",
                "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_PREFIX")) {
            environment.remove(name);
        }
        environment.put("GIT_OPTIONAL_LOCKS", "0");
        environment.put("GIT_NO_LAZY_FETCH", "1");
        environment.put("GIT_NO_REPLACE_OBJECTS", "1");
        environment.put("GIT_TERMINAL_PROMPT", "0");
        return builder;
    }

    /**
     * @return вывод команды; пусто, если git завершился с ошибкой, не ответил вовремя либо не установлен
     */
    public static Optional<String> run(Path directory, String... arguments) {
        Process process;
        try {
            process = command(directory, arguments).start();
        } catch (IOException unavailable) {
            return Optional.empty();
        }
        // Читаем параллельно с ожиданием процесса. Иначе при заполненном stdout или зависшем git
        // управление не дошло бы до проверки тайм-аута.
        FutureTask<byte[]> output = new FutureTask<>(() -> {
            try (InputStream stream = process.getInputStream()) {
                return stream.readAllBytes();
            }
        });
        Thread.startVirtualThread(output);
        try {
            process.getOutputStream().close();
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
                return Optional.empty();
            }
            return Optional.of(new String(output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), StandardCharsets.UTF_8));
        } catch (IOException | ExecutionException | TimeoutException failure) {
            return Optional.empty();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            output.cancel(true);
        }
    }
}
