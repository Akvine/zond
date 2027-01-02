package probes;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Отдельная JVM исполняет только небольшие программы из MutationPrograms. Внешние проекты сюда не передаются. */
public final class Counter {
    private static final String MARKER = "sentinel-test-payload";
    private static long operations;
    private static int messages;

    private Counter() {
    }

    public record Probe(int id) {
        @Override
        public int hashCode() {
            return id;
        }

        @Override
        public boolean equals(Object input) {
            operations++;
            return input instanceof Probe other && id == other.id;
        }
    }

    public static final class Transport extends URLStreamHandler {
        @Override
        public URLConnection openConnection(URL url) {
            return new URLConnection(url) {
                @Override
                public void connect() {
                    if (!connected) {
                        connected = true;
                        operations++;
                    }
                }

                @Override
                public InputStream getInputStream() {
                    connect();
                    return new ByteArrayInputStream(new byte[] {1});
                }
            };
        }
    }

    public static final class Output extends Handler {
        @Override
        public void publish(LogRecord record) {
            messages++;
            if (record.getMessage().contains(MARKER)) {
                operations++;
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    public static PreparedStatement database() {
        return (PreparedStatement) Proxy.newProxyInstance(Counter.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, (proxy, method, values) -> {
                    String name = method.getName();
                    if (name.startsWith("execute")) {
                        operations++;
                    }
                    return switch (name) {
                        case "executeBatch" -> new int[]{1};
                        case "executeLargeBatch" -> new long[]{1};
                        case "executeUpdate" -> 1;
                        case "executeLargeUpdate" -> 1L;
                        case "setString", "addBatch" -> null;
                        default -> throw new UnsupportedOperationException(name);
                    };
                });
    }

    public static void verifyException(Method method, int n) throws Exception {
        for (int i = 0; i < n; i++) {
            IOException problem = new IOException("injected");
            try {
                method.invoke(null, problem);
                throw new IllegalStateException("Отсутствует исключение");
            } catch (InvocationTargetException wrapper) {
                Throwable cause = wrapper.getCause();
                for (int depth = 0; cause != null && cause != problem && depth < 8; depth++) {
                    cause = cause.getCause();
                }
                if (cause != problem) {
                    operations++;
                }
            }
        }
    }

    public static void verifyDivision(Method method, int n) throws Exception {
        for (int i = 0; i < n; i++) {
            try {
                method.invoke(null, i);
            } catch (InvocationTargetException wrapper) {
                if (!(wrapper.getCause() instanceof ArithmeticException)) {
                    throw wrapper;
                }
                operations++;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        URL.setURLStreamHandlerFactory(name -> name.equals("https") ? new Transport() : null);
        PreparedStatement statement = database();
        Logger sink = Logger.getAnonymousLogger();
        sink.setUseParentHandlers(false);
        sink.addHandler(new Output());
        List<String> programs = Files.readAllLines(Path.of("programs.txt"));
        for (int n : new int[]{37, 127, 263}) {
            List<Object> rows = new ArrayList<>();
            List<Object> other = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                rows.add(new Probe(i));
                other.add(new Probe(i + n));
                ids.add(Integer.toString(i));
            }
            for (String line : programs) {
                String[] test = line.split(" ");
                Class<?> type = Class.forName("probes." + test[0]);
                operations = 0;
                messages = 0;
                switch (test[1]) {
                    case "lookup" -> type.getMethod("apply", List.class, List.class).invoke(null, rows, other);
                    case "transport" -> type.getMethod("apply", List.class).invoke(null, ids);
                    case "jdbc" -> type.getMethod("apply", List.class, PreparedStatement.class)
                            .invoke(null, ids, statement);
                    case "privacy" -> {
                        type.getMethod("apply", Logger.class, String.class).invoke(null, sink, MARKER);
                        if (messages != 1) {
                            throw new IllegalStateException("Событие лога не воспроизведено ровно один раз");
                        }
                    }
                    case "arithmetic" -> verifyDivision(type.getMethod("apply", int.class), n);
                    case "cause" -> verifyException(type.getMethod("apply", IOException.class), n);
                    default -> throw new IllegalArgumentException(test[1]);
                }
                System.out.printf("%s,%d,%d%n", test[0], n, operations);
            }
        }
    }
}
