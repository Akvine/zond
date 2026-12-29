package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** От наиболее конкретного исключения к его предкам. Классы проверяемого проекта не загружаются. */
public final class ExceptionHierarchy {
    private static final int MAX_DEPTH = 24;
    private static final Map<String, Class<?>> JDK = jdkTypes();

    private ExceptionHierarchy() {
    }

    public static Map<String, Class<?>> jdkTypes() {
        Map<String, Class<?>> types = new HashMap<>();
        types.put("Throwable", Throwable.class);
        for (Class<?> exception : List.of(
                java.io.FileNotFoundException.class, java.io.EOFException.class,
                java.io.UnsupportedEncodingException.class, java.io.UTFDataFormatException.class,
                java.io.InvalidClassException.class,
                java.io.NotSerializableException.class, java.io.StreamCorruptedException.class,
                java.io.WriteAbortedException.class, java.io.UncheckedIOException.class,
                java.net.MalformedURLException.class, java.net.PortUnreachableException.class,
                java.net.NoRouteToHostException.class, java.net.BindException.class,
                java.net.ProtocolException.class, java.net.UnknownServiceException.class,
                java.net.http.HttpConnectTimeoutException.class, java.net.http.HttpTimeoutException.class,
                javax.net.ssl.SSLHandshakeException.class, javax.net.ssl.SSLPeerUnverifiedException.class,
                java.net.SocketTimeoutException.class, java.net.UnknownHostException.class,
                java.net.ConnectException.class, java.net.URISyntaxException.class,
                java.nio.file.NoSuchFileException.class, java.nio.file.FileAlreadyExistsException.class,
                java.nio.file.AccessDeniedException.class, java.nio.file.DirectoryNotEmptyException.class,
                java.nio.file.FileSystemLoopException.class, java.nio.file.NotDirectoryException.class,
                java.nio.file.AtomicMoveNotSupportedException.class, java.nio.charset.CharacterCodingException.class,
                java.nio.channels.ClosedChannelException.class, java.nio.channels.AsynchronousCloseException.class,
                java.sql.SQLTransientConnectionException.class, java.sql.SQLInvalidAuthorizationSpecException.class,
                java.sql.SQLDataException.class, java.sql.SQLFeatureNotSupportedException.class,
                java.sql.SQLRecoverableException.class, java.sql.SQLClientInfoException.class, java.sql.SQLWarning.class,
                java.sql.SQLTimeoutException.class, java.sql.SQLIntegrityConstraintViolationException.class,
                java.sql.SQLSyntaxErrorException.class, java.sql.SQLTransactionRollbackException.class,
                java.sql.BatchUpdateException.class, java.sql.SQLNonTransientConnectionException.class,
                InterruptedException.class, ReflectiveOperationException.class, ClassNotFoundException.class,
                IllegalAccessException.class, InstantiationException.class, NoSuchMethodException.class,
                NoSuchFieldException.class, java.lang.reflect.InvocationTargetException.class,
                java.util.concurrent.TimeoutException.class, java.util.concurrent.ExecutionException.class,
                java.security.GeneralSecurityException.class, java.security.cert.CertificateException.class,
                java.security.KeyStoreException.class, java.security.NoSuchAlgorithmException.class,
                java.security.NoSuchProviderException.class, java.security.cert.CertificateExpiredException.class,
                java.security.cert.CertificateEncodingException.class, java.security.SignatureException.class,
                java.security.KeyManagementException.class, java.security.spec.InvalidKeySpecException.class,
                java.security.InvalidAlgorithmParameterException.class, java.security.UnrecoverableKeyException.class,
                java.util.zip.ZipException.class, java.util.zip.DataFormatException.class, java.text.ParseException.class,
                java.util.concurrent.BrokenBarrierException.class, java.util.concurrent.CancellationException.class,
                java.util.concurrent.CompletionException.class, java.util.NoSuchElementException.class,
                java.time.format.DateTimeParseException.class,
                java.security.InvalidKeyException.class,
                IllegalStateException.class, SecurityException.class, NumberFormatException.class, ArrayIndexOutOfBoundsException.class,
                StringIndexOutOfBoundsException.class, NullPointerException.class, ArithmeticException.class,
                UnsupportedOperationException.class, ClassCastException.class, AssertionError.class)) {
            for (Class<?> type = exception; type != Throwable.class; type = type.getSuperclass()) {
                types.put(type.getSimpleName(), type);
            }
        }
        return Map.copyOf(types);
    }

    public static String standardName(String name) {
        Class<?> type = JDK.get(name);
        return type == null ? name : type.getName();
    }

    public static List<String> of(Node site, String name) {
        ProjectDeclarations declarations = ProjectDeclarations.of(site);
        List<String> result = new ArrayList<>();
        String current = name;
        while (current != null && !current.isEmpty() && result.size() < MAX_DEPTH && !result.contains(current)) {
            result.add(current);
            if ("Throwable".equals(current)) {
                break;
            }
            TypeDeclaration<?> declaration = declarations.find(current, site).orElse(null);
            if (declaration instanceof ClassOrInterfaceDeclaration owner && owner.getExtendedTypes().size() == 1) {
                current = owner.getExtendedTypes().get(0).getNameAsString();
            } else {
                Class<?> parent = JDK.get(current);
                current = parent == null ? null : parent.getSuperclass().getSimpleName();
            }
        }
        return List.copyOf(result);
    }

    public static boolean unchecked(List<String> hierarchy) {
        return hierarchy.contains("RuntimeException") || hierarchy.contains("Error");
    }

    public static Set<String> caughtBy(List<String> hierarchy) {
        if (hierarchy.contains("Throwable")) {
            return Set.copyOf(hierarchy);
        }
        List<String> names = new ArrayList<>(hierarchy);
        names.add("Exception");
        names.add("Throwable");
        return Set.copyOf(names);
    }
}
