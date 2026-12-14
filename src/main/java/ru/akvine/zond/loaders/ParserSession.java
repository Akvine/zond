package ru.akvine.zond.loaders;

import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;

import java.util.function.Supplier;

/**
 * JavaParserFacade хранит решатель типов и через него деревья проекта в статическом кеше.
 * Очищаем кеш после завершения последнего сканирования, включая аварийный выход.
 */
public final class ParserSession {
    private static int activeScans;

    private ParserSession() {
    }

    public static <T> T run(Supplier<T> scan) {
        synchronized (JavaParserFacade.class) {
            activeScans++;
        }
        try {
            return scan.get();
        } finally {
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
