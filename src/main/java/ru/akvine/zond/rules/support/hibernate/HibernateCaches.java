package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;

/** Разделяет кеши Hibernate L2 и результатов запросов. @Cacheable из Spring описывает другой механизм. */
public final class HibernateCaches {
    private static final String SECOND_LEVEL = "hibernate.cache.use_second_level_cache";
    private static final String QUERIES = "hibernate.cache.use_query_cache";
    private static final String CACHEABLE = "org.hibernate.cacheable";

    private HibernateCaches() {
    }

    public static void readOnly(Review scan) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        if (disabled(scan, SECOND_LEVEL) || mappings.entities().stream().noneMatch(HibernateCaches::readOnlyEntity)) {
            return;
        }
        ManagedWrites.each(scan, write -> {
            if (readOnlyEntity(write.entity()) && ManagedWrites.mutable(write)) {
                write.report(scan, "Обновление " + write.entity().getNameAsString()
                        + " несовместимо с @Cache(usage = READ_ONLY). Если L2 включён, Hibernate может отказать"
                        + " в записи. Проверьте, нужна ли изменяемой сущности другая стратегия.");
            }
        });
    }

    private static boolean readOnlyEntity(ClassOrInterfaceDeclaration entity) {
        return HibernateMappings.hibernate(entity, "Cache").flatMap(annotation -> Queries.member(annotation, "usage"))
                .filter(usage -> LibrarySymbols.constantOwner(usage, "org.hibernate.annotations.CacheConcurrencyStrategy")
                        && LibrarySymbols.constantName(usage).equals("READ_ONLY")).isPresent();
    }

    public static void ineffective(Review scan) {
        boolean entityCache = disabled(scan, SECOND_LEVEL);
        boolean queryCache = disabled(scan, QUERIES);
        if (!entityCache && !queryCache) {
            return;
        }
        HibernateMappings mappings = HibernateMappings.of(scan);
        if (entityCache) {
            for (ClassOrInterfaceDeclaration entity : mappings.entities()) {
                entityOption(entity).ifPresent(annotation -> scan.report(annotation,
                        SECOND_LEVEL + "=false. Проверьте, намеренно ли отключён кеш сущности "
                                + entity.getNameAsString() + " в активной конфигурации."));
            }
        }
        if (queryCache) {
            String detail = QUERIES + "=false. Настройка cacheable не включит кеш результатов этого запроса.";
            scan.calls("setCacheable", "setHint")
                    .filter(call -> queryOption(call, mappings))
                    .filter(call -> enabled(call.getArgument(call.getArguments().size() - 1)))
                    .filter(call -> QuerySession.factory(call).map(OrmCalls::session).isPresent())
                    .filter(call -> QuerySession.executions(call, option -> queryOption(option, mappings)).findAny().isPresent())
                    .forEach(call -> scan.report(call, detail));
            scan.context().sources().forEach(file -> {
                for (AnnotationExpr annotation : file.nodesOf(AnnotationExpr.class)) {
                    if (annotation.getName().getIdentifier().equals("QueryHint")
                            && JpaEntities.persistenceAnnotation(annotation)
                            && Queries.member(annotation, "name").filter(name -> cacheHint(name, mappings)).isPresent()
                            && Queries.member(annotation, "value").filter(HibernateCaches::enabled).isPresent()) {
                        scan.report(annotation, detail);
                    }
                }
            });
        }
    }

    private static boolean disabled(Review scan, String key) {
        SpringConditions settings = SpringConditions.of(scan.context());
        String wrapped = "spring.jpa.properties." + key;
        if (settings.hasSetting(wrapped) && settings.hasSetting(key)) {
            return settings.setting(wrapped).filter("false"::equalsIgnoreCase).isPresent()
                    && settings.setting(key).filter("false"::equalsIgnoreCase).isPresent();
        }
        return settings.setting(settings.hasSetting(wrapped) ? wrapped : key).filter("false"::equalsIgnoreCase).isPresent();
    }

    private static Optional<AnnotationExpr> entityOption(ClassOrInterfaceDeclaration entity) {
        Optional<AnnotationExpr> hibernate = HibernateMappings.hibernate(entity, "Cache");
        if (hibernate.isPresent()) {
            return hibernate.filter(annotation -> Queries.member(annotation, "usage")
                    .filter(value -> !LibrarySymbols.constantName(value).equals("NONE")).isPresent());
        }
        return HibernateMappings.jpa(entity, "Cacheable")
                .filter(annotation -> annotation.getName().getQualifier().isPresent()
                        || LibraryTypes.imported(annotation, "jakarta.persistence.Cacheable", "Cacheable")
                        || LibraryTypes.imported(annotation, "javax.persistence.Cacheable", "Cacheable"))
                .filter(annotation -> {
                    List<Expression> values = AnnotationValues.expressions(annotation, Set.of("value"));
                    return values.isEmpty() || values.size() == 1 && enabled(values.getFirst());
                });
    }

    private static boolean queryOption(MethodCallExpr call, HibernateMappings mappings) {
        return call.getNameAsString().equals("setCacheable") && call.getArguments().size() == 1
                || call.getNameAsString().equals("setHint") && call.getArguments().size() == 2
                && cacheHint(call.getArgument(0), mappings);
    }

    private static boolean enabled(Expression expression) {
        return ConstantValues.evaluate(expression)
                .filter(value -> Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value))).isPresent();
    }

    private static boolean cacheHint(Expression expression, HibernateMappings mappings) {
        return mappings.text(expression).filter(CACHEABLE::equals).isPresent()
                || LibrarySymbols.constantName(expression).equals("HINT_CACHEABLE")
                && (LibrarySymbols.constantOwner(expression, "org.hibernate.jpa.HibernateHints")
                || LibrarySymbols.constantOwner(expression, "org.hibernate.jpa.QueryHints"));
    }
}
