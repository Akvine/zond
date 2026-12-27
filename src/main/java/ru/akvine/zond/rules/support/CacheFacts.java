package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.rules.support.cache.CacheInputs;
import ru.akvine.zond.rules.support.cache.CacheKey;
import ru.akvine.zond.rules.support.cache.CacheOperations;
import ru.akvine.zond.rules.support.cache.CacheOperations.Operation;
import ru.akvine.zond.rules.support.cache.CacheOperations.Region;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Общие факты для проверки соответствия ключей чтения, записи и удаления. */
public final class CacheFacts {
    private static final Pattern TENANT = Pattern.compile("(?i)(tenant|org|organization|company)(id|key|code)?");
    private static final Set<String> WRAPPERS = Set.of("Optional", "java.util.Optional");
    private final List<Entry> entries;

    public record Entry(Region region, Operation operation, CacheKey key, String payload) {
        public MethodDeclaration method() {
            return operation.method();
        }

        public AnnotationExpr annotation() {
            return operation.annotation();
        }

        public boolean reader() {
            return operation.kind().equals(CacheOperations.READ);
        }

        public boolean unconditional() {
            return !operation.conditional() && !operation.allEntries() && key.known();
        }
    }

    private CacheFacts(Review scan) {
        List<Entry> result = new ArrayList<>();
        for (Operation op : CacheOperations.of(scan).all()) {
            if (!op.active() || !op.resolved()) {
                continue;
            }
            CacheKey key = CacheKey.of(op);
            String payload = payload(op.method());
            for (Region region : op.regions()) {
                result.add(new Entry(region, op, key, payload));
            }
        }
        entries = List.copyOf(result);
    }

    public static List<Entry> entries(Review scan) {
        return scan.context().indexes().module(CacheFacts.class, () -> new CacheFacts(scan)).entries;
    }

    public static List<Entry> entries(Review scan, String kind) {
        return entries(scan).stream().filter(entry -> entry.operation().kind().equals(kind)).toList();
    }

    private static String payload(MethodDeclaration method) {
        String declared = method.getTypeAsString();
        int open = declared.indexOf('<');
        if (open > 0 && declared.endsWith(">") && WRAPPERS.contains(declared.substring(0, open))) {
            declared = declared.substring(open + 1, declared.length() - 1);
        }
        return CacheKey.boxed(declared);
    }

    public static void missing(Review scan, boolean tenant) {
        for (Entry entry : entries(scan, CacheOperations.READ)) {
            if (!entry.unconditional()) {
                continue;
            }
            MethodDeclaration method = entry.method();
            if (!tenant && entry.operation().key().isBlank()) {
                continue;
            }
            CacheInputs dependencies = CacheInputs.of(scan, method);
            if (tenant && dependencies.tenantContext() && !entry.key().projected()) {
                scan.report(entry.annotation(), "Ключ кеша " + entry.region().name()
                        + " не учитывает контекст арендатора, из которого читается результат");
                continue;
            }
            for (int i = 0; i < method.getParameters().size(); i++) {
                String name = method.getParameter(i).getNameAsString();
                if (TENANT.matcher(name).matches() == tenant && !entry.key().includes(i)
                        && dependencies.positions().contains(i)) {
                    scan.report(entry.annotation(), "Кеш " + entry.region().name()
                            + " не учитывает параметр " + name + " в возвращаемом выражении");
                }
            }
        }
    }
}
