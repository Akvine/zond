package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.experimental.UtilityClass;

@UtilityClass
public class CacheFacts {
    private static final Pattern LITERAL = Pattern.compile("'[^']*'|\\d+");
    private static final Pattern TENANT = Pattern.compile("(?i)(tenant|org|organization|company)(id|key|code)?");

    public record Entry(String region, MethodDeclaration method, AnnotationExpr annotation, String key) {}

    public List<Entry> entries(Review scan, String kind) {
        List<Entry> values = new ArrayList<>();
        boolean custom = scan.classes().all().stream()
                .anyMatch(t -> t.getImplementedTypes().stream()
                                .anyMatch(i -> i.getNameAsString().equals("CachingConfigurer"))
                        && !t.getMethodsByName("keyGenerator").isEmpty());
        scan.methods().filter(m -> !m.isPrivate() && !m.isStatic()).forEach(m -> {
            Optional<AnnotationExpr> config =
                    m.findAncestor(ClassOrInterfaceDeclaration.class).flatMap(t -> Annotations.find(t, "CacheConfig"));
            for (AnnotationExpr a : CacheAnnotations.find(m, Set.of(kind))) {
                if (custom && member(a, "key").isEmpty()
                        || dynamic(a)
                        || config.filter(CacheFacts::dynamic).isPresent()
                        || !member(a, "condition").isEmpty()
                        || member(a, "allEntries").equals("true")) {
                    continue;
                }
                Set<String> names = CacheAnnotations.names(a);
                if (names.isEmpty()) {
                    names = config.map(CacheAnnotations::names).orElse(Set.of());
                }
                for (String name : names) {
                    if (!name.isBlank()) {
                        values.add(new Entry(name, m, a, key(m, member(a, "key"))));
                    }
                }
            }
        });
        return values;
    }

    private boolean dynamic(AnnotationExpr a) {
        return !member(a, "keyGenerator").isEmpty()
                || !member(a, "cacheResolver").isEmpty()
                || !member(a, "cacheManager").isEmpty();
    }

    // Ключ по умолчанию зависит от аргументов. Для SpEL сопоставляем #id, #p0 и #a0.
    private String key(MethodDeclaration m, String key) {
        if (key.isEmpty()) {
            return m.getParameters().stream()
                    .map(Parameter::getTypeAsString)
                    .toList()
                    .toString();
        }
        for (int i = 0; i < m.getParameters().size(); i++) {
            Parameter p = m.getParameter(i);
            if (key.equals("#" + p.getNameAsString()) || key.equals("#p" + i) || key.equals("#a" + i)) {
                return "[" + p.getTypeAsString() + "]";
            }
        }
        if (LITERAL.matcher(key).matches()) {
            return "literal:" + key;
        }
        return "";
    }

    public boolean tenant(String name) {
        return TENANT.matcher(name).matches();
    }

    public void missing(Review scan, boolean tenant) {
        for (Entry entry : entries(scan, "Cacheable")) {
            MethodDeclaration m = entry.method();
            String key = member(entry.annotation(), "key");
            if (key.contains("#root") || key.contains("T(") || key.contains("@")) {
                continue;
            }
            if (tenant
                    && !key.toLowerCase(Locale.ROOT).contains("tenant")
                    && inside(m)
                            .anyMatch(c -> named(c, "getTenantId", "currentTenant", "getCurrentTenant")
                                    && receiver(c).contains("Tenant"))) {
                scan.report(entry.annotation(), "Ключ кеша " + entry.region() + " не учитывает контекст арендатора");
                continue;
            }
            if (key.isBlank()) {
                continue;
            }
            for (int i = 0; i < m.getParameters().size(); i++) {
                String name = m.getParameter(i).getNameAsString();
                if (tenant(name) != tenant || references(key, name, i)) {
                    continue;
                }
                if (m.findFirst(ReturnStmt.class, r -> method(r).orElse(null) == m && uses(r, name))
                        .isPresent()) {
                    scan.report(
                            entry.annotation(),
                            "Кеш " + entry.region() + " не учитывает параметр " + name + " в возвращаемом выражении");
                }
            }
        }
    }

    private static final Pattern REFERENCE = Pattern.compile("#([a-zA-Z_$][a-zA-Z0-9_$]*)");

    private boolean references(String expression, String name, int index) {
        Matcher matches = REFERENCE.matcher(expression);
        while (matches.find()) {
            String ref = matches.group(1);
            if (ref.equals(name) || ref.equals("p" + index) || ref.equals("a" + index)) {
                return true;
            }
        }
        return false;
    }
}
