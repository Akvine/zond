package ru.akvine.zond.loaders;

import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Supplier;

/**
 * JavaParserFacade хранит решатель типов и через него деревья проекта в статическом кеше.
 * Очищаем кеш после завершения последнего сканирования, включая аварийный выход.
 */
public final class ParserSession {
    private static final int MAX_IDLE_ARCHIVES = 24;
    private static final ThreadLocal<ClassFiles.Pool> ARCHIVES = new ThreadLocal<>();
    private static final ClassFiles.Pool DIRECT = new ClassFiles.Pool(0);
    private static int activeScans;

    private ParserSession() {
    }

    /** Индексы получают ссылку при создании и передают её рабочим потокам вместе с решателем. */
    public static ClassFiles.Pool archives() {
        ClassFiles.Pool active = ARCHIVES.get();
        return active == null ? DIRECT : active;
    }

    public static <T> T run(Supplier<T> scan) {
        synchronized (JavaParserFacade.class) {
            activeScans++;
        }
        ClassFiles.Pool previous = ARCHIVES.get();
        try (ClassFiles.Pool current = new ClassFiles.Pool(MAX_IDLE_ARCHIVES)) {
            ARCHIVES.set(current);
            return scan.get();
        } catch (IOException failure) {
            throw new UncheckedIOException("Не удалось закрыть архивы зависимостей", failure);
        } finally {
            if (previous == null) {
                ARCHIVES.remove();
            } else {
                ARCHIVES.set(previous);
            }
            // В JavaParser 3.27 get() синхронизирован на классе, а clearInstances() нет.
            synchronized (JavaParserFacade.class) {
                activeScans--;
                if (activeScans == 0) {
                    JavaParserFacade.clearInstances();
                }
            }
        }
    }
}
