package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;
import java.util.Set;

/** Тождество явного кеша сохраняется через алиасы RedisTemplate, ValueOperations и getCache(). */
public record CacheAccess(MethodCallExpr site, Expression owner, String name, boolean redis) {
    private static final Set<String> REDIS = Set.of("RedisTemplate", "StringRedisTemplate", "RedisOperations");
    private static final Set<String> LOCAL = Set.of("Cache", "LoadingCache", "CaffeineCache", "ConcurrentMapCache",
            "RedisCache");
    private static final Set<String> VALUE = Set.of("ValueOperations");

    public static boolean supported(String type) {
        return LOCAL.contains(type) || REDIS.contains(type) || VALUE.contains(type);
    }

    public static Optional<CacheAccess> of(MethodCallExpr site) {
        Expression receiver = site.getScope().map(Nodes::unwrap).orElse(null);
        if (receiver == null) {
            return Optional.empty();
        }
        Expression source = unwrap(receiver);
        if (source instanceof MethodCallExpr call) {
            Expression root = call.getScope().orElse(null);
            if (root == null) {
                return Optional.empty();
            }
            if (Evidence.named(call, "opsForValue") && REDIS.contains(Evidence.receiverType(call))) {
                return Optional.of(new CacheAccess(site, root, "", true));
            }
            if (Evidence.named(call, "getCache") && call.getArguments().size() == 1
                    && Evidence.receiverType(call).endsWith("CacheManager")) {
                return ConstantValues.evaluate(call.getArgument(0)).filter(String.class::isInstance)
                        .map(String.class::cast).map(name -> new CacheAccess(site, root, name, false));
            }
        }
        String type = Evidence.receiverType(site);
        if (REDIS.contains(type) || VALUE.contains(type)) {
            return Optional.of(new CacheAccess(site, receiver, "", true));
        }
        if (LOCAL.contains(type)) {
            return Optional.of(new CacheAccess(site, receiver, "", type.equals("RedisCache")));
        }
        return Optional.empty();
    }

    private static Expression unwrap(Expression receiver) {
        Node root = LocalTypes.aliasRoot(receiver).orElse(null);
        if (root instanceof VariableDeclarator variable && LocalTypes.stableLocal(receiver).isPresent()
                && !ConstantValues.isReassigned(variable)) {
            return variable.getInitializer().map(Nodes::unwrap).orElse(receiver);
        }
        return receiver;
    }

    public boolean sameStore(CacheAccess other) {
        return redis == other.redis && name.equals(other.name) && sameReference(owner, other.owner);
    }

    public boolean sameEntry(CacheAccess other) {
        return sameStore(other) && !site.getArguments().isEmpty() && !other.site.getArguments().isEmpty()
                && sameKey(site.getArgument(0), other.site.getArgument(0));
    }

    public static boolean sameKey(Expression left, Expression right) {
        if (sameReference(left, right)) {
            return true;
        }
        Optional<Object> a = ConstantValues.evaluate(left);
        Optional<Object> b = ConstantValues.evaluate(right);
        return a.isPresent() && a.equals(b);
    }

    private static boolean sameReference(Expression first, Expression second) {
        Node declaration = LocalTypes.aliasRoot(first).orElse(null);
        return declaration != null && LocalTypes.aliasRoot(second).orElse(null) == declaration
                && !ConstantValues.isReassigned(declaration);
    }
}
