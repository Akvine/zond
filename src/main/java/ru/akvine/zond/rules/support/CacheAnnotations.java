package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import lombok.experimental.UtilityClass;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Аннотации кеша Spring: что метод кладет в кеш, что из него убирает и как кеш называется
 */
@UtilityClass
public class CacheAnnotations {
    private static final String PACKAGE = "org.springframework.cache.annotation";
    public static final String CACHEABLE = "Cacheable";
    public static final String CACHE_CONFIG = "CacheConfig";
    // @CachePut заменяет запись свежей - устаревшей она после этого не останется
    public static final Set<String> EVICTING = Set.of("CacheEvict", "CachePut");
    private static final String VALUE = "value";
    private static final String CACHE_NAMES = "cacheNames";

    /**
     * @return аннотации с такими именами на методе или классе, в том числе вложенные в @Caching
     */
    public List<AnnotationExpr> find(NodeWithAnnotations<?> node, Set<String> names) {
        return node.getAnnotations().stream()
                .filter(annotation -> AnnotationOrigin.matches(annotation, PACKAGE))
                .flatMap(annotation -> annotation.getName().getIdentifier().equals("Caching")
                        ? annotation.findAll(AnnotationExpr.class).stream() : java.util.stream.Stream.of(annotation))
                .filter(annotation -> names.contains(annotation.getName().getIdentifier()))
                .filter(annotation -> AnnotationOrigin.matches(annotation, PACKAGE))
                .toList();
    }

    public boolean has(NodeWithAnnotations<?> node, Set<String> names) {
        return !find(node, names).isEmpty();
    }

    /** Имена областей разрешаем в классе объявления. Неизвестные имена не объединяем по имени поля. */
    public Set<String> names(AnnotationExpr annotation, ProjectClasses classes) {
        Set<String> result = new LinkedHashSet<>();
        for (Expression item : AnnotationValues.expressions(annotation, Set.of(VALUE, CACHE_NAMES))) {
            AnnotationValues.text(item, classes).filter(name -> !name.isBlank()).ifPresent(result::add);
        }
        return result;
    }

    public Optional<String> option(AnnotationExpr annotation, String name, ProjectClasses classes) {
        return Queries.member(annotation, name).flatMap(expression -> AnnotationValues.text(expression, classes))
                .map(String::trim).filter(value -> !value.isEmpty());
    }

    public boolean flag(AnnotationExpr annotation, String name) {
        return Queries.member(annotation, name).flatMap(ConstantValues::condition).orElse(false);
    }
}
