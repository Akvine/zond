package audit;
import java.io.InputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class Transport {
    public int fromHttpsChain(List<Integer> ids) throws IOException {
        int bytes = 0;
        for (Integer id : ids) {
            try (InputStream input = URI.create("https://example.invalid/" + id).toURL().openStream()) {
                bytes += input.read();
            }
        }
        return bytes;
    }
    public int fromFileChain(List<Integer> ids) throws IOException {
        int bytes = 0;
        for (Integer id : ids) {
            try (InputStream input = Path.of("data/" + id).toUri().toURL().openStream()) {
                bytes += input.read();
            }
        }
        return bytes;
    }
    public int fromHttpsVariable(List<Integer> ids) throws IOException {
        int bytes = 0;
        for (Integer id : ids) {
            URL url = URI.create("https://example.invalid/" + id).toURL();
            try (InputStream input = url.openStream()) {
                bytes += input.read();
            }
        }
        return bytes;
    }
    public int fromFileVariable(List<Integer> ids) throws IOException {
        int bytes = 0;
        for (Integer id : ids) {
            URL url = Path.of("data/" + id).toUri().toURL();
            try (InputStream input = url.openStream()) {
                bytes += input.read();
            }
        }
        return bytes;
    }
    public List<URLConnection> configureOnly(List<Integer> ids) throws IOException {
        List<URLConnection> pending = new ArrayList<>();
        for (Integer id : ids) {
            URL url = new URL("https://example.invalid/" + id);
            URLConnection connection = url.openConnection();
            connection.setReadTimeout(100);
            pending.add(connection);
        }
        return pending;
    }
    public int readRemote(List<Integer> ids) throws IOException {
        int bytes = 0;
        for (Integer id : ids) {
            URL url = new URL("https://example.invalid/" + id);
            URLConnection connection = url.openConnection();
            connection.setReadTimeout(100);
            try (InputStream input = connection.getInputStream()) {
                bytes += input.read();
            }
        }
        return bytes;
    }
    public int readLocal(List<Integer> ids) throws IOException {
        int bytes = 0;
        for (Integer id : ids) {
            URL url = new URL("file:" + Path.of("data/" + id).toAbsolutePath().toUri().getRawPath());
            try (InputStream input = url.openStream()) {
                bytes += input.read();
            }
        }
        return bytes;
    }
    public int versionOnly(HttpClient httpClient, List<Integer> ids) {
        int count = 0;
        for (Integer id : ids) {
            if (httpClient.version() == HttpClient.Version.HTTP_2) {
                count += id;
            }
        }
        return count;
    }
    public int actualSend(HttpClient httpClient, List<HttpRequest> requests) throws Exception {
        int count = 0;
        for (HttpRequest request : requests) {
            count += httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
        return count;
    }
    public int viaHelperHttps(List<Integer> ids) throws IOException {
        int total = 0;
        for (Integer id : ids) {
            total += read(URI.create("https://example.invalid/" + id).toURL());
        }
        return total;
    }
    public int viaHelperFile(List<Integer> ids) throws IOException {
        int total = 0;
        for (Integer id : ids) {
            total += read(Path.of("data/" + id).toUri().toURL());
        }
        return total;
    }
    public int read(URL url) throws IOException {
        try (InputStream input = url.openStream()) {
            return input.read();
        }
    }
}
