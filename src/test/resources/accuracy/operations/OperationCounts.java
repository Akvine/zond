import audit.Lookups;
import audit.Transport;
import audit.Writes;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.IntStream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/** Offline check. Counts logical executions, not TCP packets or database round trips. */
public final class OperationCounts {
    private static int reads;
    private static int sends;

    public static final class OfflineClient extends HttpClient {
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { throw new UnsupportedOperationException(); }
        @Override public SSLParameters sslParameters() { throw new UnsupportedOperationException(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_2; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
        @Override @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            sends++;
            return (HttpResponse<T>) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{HttpResponse.class},
                    (proxy, method, args) -> {
                        if ("statusCode".equals(method.getName())) {
                            return 200;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            throw new UnsupportedOperationException();
        }
    }

    public static void transport() throws Exception {
        URL.setURLStreamHandlerFactory(protocol -> {
            if (!protocol.equals("https")) {
                return null;
            }
            return new URLStreamHandler() {
                @Override public URLConnection openConnection(URL url) {
                    return new URLConnection(url) {
                        @Override public void connect() {
                            if (!connected) {
                                reads++;
                                connected = true;
                            }
                        }
                        @Override public InputStream getInputStream() {
                            connect();
                            return new ByteArrayInputStream(new byte[]{1});
                        }
                    };
                }
            };
        });
        List<Integer> ids = IntStream.range(0, 17).boxed().toList();
        List<HttpRequest> requests = ids.stream().map(id -> HttpRequest.newBuilder(URI.create("https://example.invalid/" + id)).GET().build()).toList();
        Path dir = Files.createDirectory(Path.of("data"));
        try {
            for (Integer id : ids) {
                Files.write(dir.resolve(id.toString()), new byte[]{1});
            }
            OfflineClient client = new OfflineClient();
            Transport transport = new Transport();
            for (Method method : sorted(Transport.class)) {
                if (method.getName().equals("read")) {
                    continue;
                }
                reads = 0;
                sends = 0;
                switch (method.getName()) {
                    case "versionOnly" -> transport.versionOnly(client, ids);
                    case "actualSend" -> transport.actualSend(client, requests);
                    default -> method.invoke(transport, ids);
                }
                System.out.printf("transport,%s,%d,%d%n", method.getName(), ids.size(), reads+sends);
            }
        } finally {
            for (Integer id : ids) {
                Files.deleteIfExists(dir.resolve(id.toString()));
            }
            Files.deleteIfExists(dir);
        }
    }

    public static void jdbc() throws Exception {
        Writes writes = new Writes();
        List<String> codes = IntStream.range(0, 17).mapToObj(i -> "x" + i).toList();
        for (Method method : sorted(Writes.class)) {
            if (method.getName().equals("write")) {
                continue;
            }
            int[] calls = new int[1];
            PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(OperationCounts.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class}, (proxy, operation, args) -> {
                        if (operation.getName().startsWith("execute")) {
                            calls[0]++;
                        }
                        return switch(operation.getName()) {
                            case "executeBatch" -> new int[]{1};
                            case "executeLargeBatch" -> new long[]{1L};
                            case "executeUpdate" -> 1;
                            case "executeLargeUpdate" -> 1L;
                            case "setString", "addBatch" -> null;
                            default -> throw new UnsupportedOperationException(operation.getName());
                        };
                    });
            method.invoke(writes,codes,ps);
            System.out.printf("jdbc,%s,%d,%d%n", method.getName(), codes.size(), calls[0]);
        }
    }

    public static void lookup() throws Exception {
        Lookups lookups = new Lookups();
        for (int n : new int[]{64, 256, 1024}) {
            List<Lookups.Key> rows = IntStream.range(0,n).mapToObj(Lookups.Key::new).toList();
            List<Lookups.Key> wanted = IntStream.range(n,2*n).mapToObj(Lookups.Key::new).toList();
            for (Method method : sorted(Lookups.class)) {
                if (method.getName().startsWith("by")) {
                    Lookups.Key.reset();
                    method.invoke(lookups, rows, wanted);
                    System.out.printf("lookup,%s,%d,%d%n", method.getName(), n, Lookups.Key.comparisons());
                }
            }
        }
    }

    public static List<Method> sorted(Class<?> cls) {
        return Arrays.stream(cls.getDeclaredMethods()).filter(method -> !method.isSynthetic())
                .sorted(Comparator.comparing(Method::getName)).toList();
    }

    public static void main(String[] args) throws Exception {
        System.out.println("group,method,n,counter");
        transport();
        jdbc();
        lookup();
    }
}
