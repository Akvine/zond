package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Аннотации, которые выполняет не сам объект, а Spring-прокси вокруг него. Прокси - наследник класса бина,
 * созданный CGLIB: он переопределяет методы и перед вызовом настоящего открывает транзакцию, уводит работу
 * в другой поток, повторяет вызов. Отсюда общие ограничения: вызов должен прийти снаружи, метод должен быть
 * переопределяемым, а бин - уже созданным.
 */
public final class ProxyAnnotations {
    // Меняют то, как метод выполняется: транзакция, другой поток, повтор, кеш, защита от сбоев (Resilience4j),
    // блокировка задачи (ShedLock)
    private static final Set<String> BEHAVIOR = Set.of(
            "Transactional", "Async", "Retryable", "Cacheable", "CachePut", "CacheEvict", "Caching", "Retry",
            "CircuitBreaker", "RateLimiter", "Bulkhead", "TimeLimiter", "SchedulerLock");
    // Проверка прав тоже идет через прокси
    private static final Set<String> SECURITY = Set.of(
            "PreAuthorize", "PostAuthorize", "PreFilter", "PostFilter", "Secured", "RolesAllowed");
    // На классе действуют на все его открытые методы
    private static final Set<String> CLASS_WIDE = Set.of(
            "Transactional", "Async", "Retryable", "Retry", "CircuitBreaker", "RateLimiter", "Bulkhead");
    // Прокси создается для бина целиком: проверка аргументов (@Validated), область видимости с прокси
    private static final Set<String> CLASS_ONLY = Set.of("Validated", "RefreshScope", "RequestScope", "SessionScope");

    private static final Set<String> CACHE = Set.of("Cacheable", "CachePut", "CacheEvict", "Caching");
    private static final Set<String> RETRY = Set.of("Retryable", "Retry");
    private static final String TRANSACTIONAL = "Transactional";
    private static final String ASYNC = "Async";

    private ProxyAnnotations() {
    }

    public record SelfInvocation(MethodDeclaration caller, Expression call,
                                 MethodDeclaration callee, AnnotationExpr annotation, boolean deferred) {
    }

    /** Сначала сопоставляем контракты с реализациями, затем разрешаем вызовы с учётом всех перегрузок. */
    public static List<SelfInvocation> selfInvocations(ClassOrInterfaceDeclaration type, Set<String> names) {
        List<MethodDeclaration> methods = type.getMethods();
        if (type.isInterface() || methods.isEmpty()) {
            return List.of();
        }
        List<TypeDeclaration<?>> ancestors = ProjectDeclarations.of(type).ancestors(type);
        Map<MethodDeclaration, AnnotationExpr> advised = new IdentityHashMap<>();
        for (MethodDeclaration method : methods) {
            if (!method.isPrivate() && !method.isStatic()) {
                advice(method, type, names, ancestors).ifPresent(a -> advised.put(method, a));
            }
        }
        for (TypeDeclaration<?> parent : ancestors) {
            if (!(parent instanceof ClassOrInterfaceDeclaration ancestor)) {
                continue;
            }
            for (MethodDeclaration method : ancestor.getMethods()) {
                if (SelfDispatch.inherited(method, type)) {
                    advice(method, ancestor, names, ProjectDeclarations.of(ancestor).ancestors(ancestor))
                            .ifPresent(annotation -> advised.put(method, annotation));
                }
            }
        }
        if (advised.isEmpty()) {
            return List.of();
        }
        List<SelfInvocation> calls = new ArrayList<>();
        Set<String> candidates = advised.keySet().stream().map(MethodDeclaration::getNameAsString)
                .collect(Collectors.toSet());
        for (MethodDeclaration caller : methods) {
            for (MethodCallExpr call : caller.findAll(MethodCallExpr.class)) {
                if (!candidates.contains(call.getNameAsString()) || Nodes.enclosingCallable(call).orElse(null) != caller
                        || !TransactionScopes.selfCall(call) && call.getScope().filter(Expression::isSuperExpr).isEmpty()
                        || LazyPipeline.insideDormantCallback(call)
                        || ConstantValues.isUnreachable(call, caller)) {
                    continue;
                }
                SelfDispatch.resolve(type, call).filter(advised::containsKey).ifPresent(callee ->
                        calls.add(new SelfInvocation(caller, call, callee, advised.get(callee), false)));
            }
            for (SelfReferences.Invocation reference : SelfReferences.of(type, caller)) {
                AnnotationExpr advice = advised.get(reference.target());
                if (advice != null) {
                    calls.add(new SelfInvocation(caller, reference.site(), reference.target(), advice, reference.deferred()));
                }
            }
        }
        return calls;
    }

    public static Optional<AnnotationExpr> advice(MethodDeclaration method, ClassOrInterfaceDeclaration owner,
                                                   Set<String> names, List<TypeDeclaration<?>> ancestors) {
        Optional<AnnotationExpr> direct = Annotations.findEffective(method, names).filter(ProxyAnnotations::recognized);
        if (direct.isPresent()) {
            return direct;
        }
        for (TypeDeclaration<?> parent : ancestors) {
            for (MethodDeclaration inherited : DeclaredMembers.of(parent).methods(method.getNameAsString())) {
                Optional<AnnotationExpr> candidate = Annotations.findEffective(inherited, names)
                        .filter(ProxyAnnotations::recognized);
                if (candidate.isPresent() && MethodSignatures.overrides(method, inherited)) {
                    return candidate;
                }
            }
        }
        if (!method.isPublic()) {
            return Optional.empty();
        }
        return Annotations.findEffective(owner, names).filter(ProxyAnnotations::recognized)
                .or(() -> ancestors.stream().flatMap(parent -> Annotations.findEffective(parent, names).stream())
                        .filter(ProxyAnnotations::recognized).findFirst());
    }

    public static boolean recognized(AnnotationExpr annotation) {
        return switch (annotation.getName().getIdentifier()) {
            case "Async" -> AnnotationOrigin.matches(annotation, "org.springframework.scheduling.annotation");
            case "Cacheable", "CachePut", "CacheEvict", "Caching" ->
                    AnnotationOrigin.matches(annotation, "org.springframework.cache.annotation");
            case "Transactional" -> AnnotationOrigin.matches(annotation, "org.springframework.transaction.annotation")
                    || AnnotationOrigin.matches(annotation, "jakarta.transaction")
                    || AnnotationOrigin.matches(annotation, "javax.transaction");
            default -> true;
        };
    }

    /**
     * @return аннотация на самом методе, которая меняет его выполнение: @Transactional, @Async, @Retryable, @Cacheable
     */
    public static Optional<AnnotationExpr> behavior(MethodDeclaration method) {
        return Annotations.find(method, BEHAVIOR);
    }

    /**
     * @return аннотация, которая действует на метод: его собственная либо аннотация класса - на открытый метод
     */
    public static Optional<AnnotationExpr> effectiveBehavior(MethodDeclaration method) {
        Optional<AnnotationExpr> own = behavior(method);
        if (own.isPresent() || !method.isPublic()) {
            return own;
        }
        return method.getParentNode()
                .filter(parent -> parent instanceof ClassOrInterfaceDeclaration)
                .flatMap(parent -> Annotations.find((ClassOrInterfaceDeclaration) parent, CLASS_WIDE));
    }

    /**
     * @return аннотация на методе, из-за которой для бина создается прокси, в том числе проверка прав
     */
    public static Optional<AnnotationExpr> onMethod(MethodDeclaration method) {
        return behavior(method).or(() -> Annotations.find(method, SECURITY));
    }

    /**
     * @return аннотация на классе, из-за которой для бина создается прокси
     */
    public static Optional<AnnotationExpr> onClass(ClassOrInterfaceDeclaration type) {
        return Annotations.find(type, CLASS_WIDE)
                .or(() -> Annotations.find(type, SECURITY))
                .or(() -> Annotations.find(type, CLASS_ONLY));
    }

    /**
     * @return что именно не произойдет, если аннотацию некому выполнить
     */
    public static String consequence(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        if (TRANSACTIONAL.equals(name)) {
            return "транзакция не откроется";
        }
        if (ASYNC.equals(name)) {
            return "метод выполнится в том же потоке";
        }
        if (RETRY.contains(name)) {
            return "повторных попыток не будет";
        }
        if (CACHE.contains(name)) {
            return "кеш задействован не будет";
        }
        return "аннотация не сработает";
    }
}
