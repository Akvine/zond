package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.JavaCredentialSites.Argument;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Контракт определяется владельцем вызова, количеством аргументов и позицией секретного параметра. */
public final class CredentialApis {
    private static final Set<String> DATA_SOURCES = Set.of("javax.sql.DataSource", "javax.sql.XADataSource",
            "javax.sql.ConnectionPoolDataSource", "com.zaxxer.hikari.HikariDataSource",
            "org.apache.commons.dbcp2.BasicDataSource", "org.springframework.jdbc.datasource.DriverManagerDataSource",
            "org.springframework.jdbc.datasource.SimpleDriverDataSource", "org.postgresql.ds.PGSimpleDataSource");
    private static final Set<String> HEADERS = Set.of("org.springframework.http.HttpHeaders",
            "org.apache.http.HttpHeaders", "jakarta.ws.rs.core.HttpHeaders", "javax.ws.rs.core.HttpHeaders",
            "com.google.common.net.HttpHeaders");
    private static final Map<String, String> BASIC = Map.of(
            "BasicAuthenticationInterceptor", "org.springframework.http.client.support.BasicAuthenticationInterceptor",
            "BasicAuthRequestInterceptor", "feign.auth.BasicAuthRequestInterceptor",
            "StorageSharedKeyCredential", "com.azure.storage.common.StorageSharedKeyCredential",
            "UsernamePasswordAuthenticationToken",
            "org.springframework.security.authentication.UsernamePasswordAuthenticationToken",
            "UsernamePasswordCredentials", "org.apache.hc.client5.http.auth.UsernamePasswordCredentials",
            "BasicAWSCredentials", "com.amazonaws.auth.BasicAWSCredentials",
            "PasswordCredential", "jakarta.resource.spi.security.PasswordCredential");

    private CredentialApis() {
    }

    public static List<Argument> call(MethodCallExpr call) {
        int arity = call.getArguments().size();
        if (arity == 0) {
            return List.of();
        }
        String method = call.getNameAsString();
        return switch (method) {
            case "of", "entry", "singletonMap" -> pairs(call);
            case "getConnection", "getXAConnection", "getPooledConnection" ->
                    arity == 2 && call.getScope().filter(scope -> DATA_SOURCES.stream()
                            .anyMatch(type -> LibraryTypes.isType(scope, type))).isPresent()
                            ? position(call, 1) : List.of();
            case "load", "store", "getKey" -> arity == 2 && on(call, "java.security.KeyStore")
                    ? position(call, 1) : List.of();
            case "setKeyEntry" -> arity == 4 && on(call, "java.security.KeyStore") ? position(call, 2) : List.of();
            case "init" -> arity == 2 && on(call, "javax.net.ssl.KeyManagerFactory") ? position(call, 1) : List.of();
            case "basic" -> (arity == 2 || arity == 3) && MethodCalls.isStaticCallOn(call, "okhttp3.Credentials")
                    ? position(call, 1) : List.of();
            case "setBasicAuth" -> arity == 1 && JavaCredentialSites.isHttpHeader(call)
                    ? position(call, 0) : List.of();
            case "create" -> aws(call);
            default -> List.of();
        };
    }

    public static boolean on(MethodCallExpr call, String owner) {
        return call.getScope().filter(scope -> LibraryTypes.isType(scope, owner)).isPresent();
    }

    public static List<Argument> position(MethodCallExpr call, int index) {
        return List.of(new Argument(call.getArgument(index), true));
    }

    public static List<Argument> aws(MethodCallExpr call) {
        String prefix = "software.amazon.awssdk.auth.credentials.";
        if (call.getArguments().size() == 2 && MethodCalls.isStaticCallOn(call, prefix + "AwsBasicCredentials")) {
            return position(call, 1);
        }
        if (call.getArguments().size() == 3 && MethodCalls.isStaticCallOn(call, prefix + "AwsSessionCredentials")) {
            return List.of(new Argument(call.getArgument(1), true), new Argument(call.getArgument(2), true));
        }
        return List.of();
    }

    public static boolean isMapFactory(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (!method.equals("entry") && !method.equals("of") && !method.equals("singletonMap")) {
            return false;
        }
        List<Expression> args = call.getArguments();
        if (args.size() < 2 || args.size() % 2 != 0 || args.size() > 20 || args.size() > 2 && !method.equals("of")) {
            return false;
        }
        String owner = method.equals("singletonMap") ? "java.util.Collections" : "java.util.Map";
        return MethodCalls.isStaticCallOn(call, owner);
    }

    public static List<Argument> pairs(MethodCallExpr call) {
        if (!isMapFactory(call)) {
            return List.of();
        }
        List<Expression> args = call.getArguments();
        List<Argument> result = new ArrayList<>();
        for (int i = 0; i < args.size(); i += 2) {
            JavaCredentialSites.pair(args.get(i), args.get(i + 1), false, false).ifPresent(result::add);
        }
        return result;
    }

    public static boolean authorization(Expression input) {
        if (!(Nodes.unwrap(input) instanceof FieldAccessExpr field)
                || !Set.of("AUTHORIZATION", "PROXY_AUTHORIZATION").contains(field.getNameAsString())) {
            return false;
        }
        Expression scope = field.getScope();
        String owner = scope.toString();
        if (HEADERS.contains(owner)) {
            return true;
        }
        return owner.equals("HttpHeaders") && HEADERS.stream()
                .anyMatch(type -> LibraryTypes.imported(scope, type, "HttpHeaders"));
    }

    public static List<Argument> constructor(ObjectCreationExpr creation) {
        String type = creation.getType().getNameAsString();
        List<Expression> args = creation.getArguments();
        if (args.size() == 1 && type.equals("PasswordProtection")
                && (LibraryTypes.isType(creation.getType(), "java.security.KeyStore.PasswordProtection")
                || creation.getType().getNameWithScope().equals("KeyStore.PasswordProtection")
                && LibraryTypes.imported(creation, "java.security.KeyStore", "KeyStore"))) {
            return List.of(new Argument(args.getFirst(), true));
        }
        if (args.size() == 3 && type.equals("BasicSessionCredentials")
                && LibraryTypes.isType(creation.getType(), "com.amazonaws.auth.BasicSessionCredentials")) {
            return List.of(new Argument(args.get(1), true), new Argument(args.get(2), true));
        }
        if (args.size() != 2 && args.size() != 3) {
            return List.of();
        }
        String owner = BASIC.get(type);
        boolean known = owner != null && LibraryTypes.isType(creation.getType(), owner);
        if (type.equals("PasswordAuthentication") && args.size() == 2) {
            known = LibraryTypes.isType(creation.getType(), "java.net.PasswordAuthentication")
                    || LibraryTypes.isType(creation.getType(), "jakarta.mail.PasswordAuthentication")
                    || LibraryTypes.isType(creation.getType(), "javax.mail.PasswordAuthentication");
        }
        return known ? List.of(new Argument(args.get(1), true)) : List.of();
    }
}
