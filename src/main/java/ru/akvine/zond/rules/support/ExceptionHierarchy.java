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
    private static final Map<String, String> JDK = parents();

    private ExceptionHierarchy() {
    }

    private static Map<String, String> parents() {
        Map<String, String> parents = new HashMap<>();
        for (Class<?> exception : List.of(
                java.io.FileNotFoundException.class, java.io.EOFException.class,
                java.io.UnsupportedEncodingException.class, java.net.MalformedURLException.class,
                java.net.SocketTimeoutException.class, java.net.UnknownHostException.class,
                java.net.ConnectException.class, java.net.URISyntaxException.class,
                java.nio.file.NoSuchFileException.class, java.nio.file.FileAlreadyExistsException.class,
                java.sql.SQLTimeoutException.class, java.sql.SQLIntegrityConstraintViolationException.class,
                java.sql.SQLSyntaxErrorException.class, java.sql.SQLTransactionRollbackException.class,
                java.sql.BatchUpdateException.class, java.sql.SQLNonTransientConnectionException.class,
                InterruptedException.class, ReflectiveOperationException.class, ClassNotFoundException.class,
                IllegalAccessException.class, InstantiationException.class, NoSuchMethodException.class,
                NoSuchFieldException.class, java.lang.reflect.InvocationTargetException.class,
                java.util.concurrent.TimeoutException.class, java.util.concurrent.ExecutionException.class,
                java.security.GeneralSecurityException.class, java.security.cert.CertificateException.class,
                java.security.KeyStoreException.class, java.security.NoSuchAlgorithmException.class,
                java.security.InvalidKeyException.class, java.text.ParseException.class,
                IllegalStateException.class, SecurityException.class, NumberFormatException.class, ArrayIndexOutOfBoundsException.class,
                StringIndexOutOfBoundsException.class, NullPointerException.class, ArithmeticException.class,
                UnsupportedOperationException.class, ClassCastException.class, AssertionError.class)) {
            for (Class<?> type = exception; type != Throwable.class; type = type.getSuperclass()) {
                parents.put(type.getSimpleName(), type.getSuperclass().getSimpleName());
            }
        }
        return Map.copyOf(parents);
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
                current = JDK.get(current);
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
