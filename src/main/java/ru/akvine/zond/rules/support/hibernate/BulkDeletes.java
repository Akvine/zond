package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringDataTypes;
import ru.akvine.zond.rules.support.SqlTokens;

/** Массовый DML не вызывает обработчик удаления каждой строки. Встроенный @SoftDelete участвует в HQL отдельно. */
public final class BulkDeletes {
    private final Review scan;
    private final HibernateMappings mappings;

    private BulkDeletes(Review scan) {
        this.scan = scan;
        this.mappings = HibernateMappings.of(scan);
    }

    public static void inspect(Review scan) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        if (mappings.entities().stream().noneMatch(type -> HibernateMappings.hibernate(type, "SQLDelete").isPresent()
                || HibernateMappings.hibernate(type, "SoftDelete").isPresent())) {
            return;
        }
        BulkDeletes checker = new BulkDeletes(scan);
        scan.calls("createQuery", "createMutationQuery", "createNativeQuery", "createNativeMutationQuery")
                .forEach(checker::query);
        scan.calls("deleteAllInBatch", "deleteAllByIdInBatch", "deleteInBatch").forEach(checker::batch);
        scan.methods().filter(method -> !method.getAnnotations().isEmpty()).forEach(checker::declaredQuery);
    }

    private void query(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || OrmCalls.session(call) == null) {
            return;
        }
        QueryTexts.constant(call.getArgument(0)).ifPresent(text ->
                statement(call, text, call.getNameAsString().startsWith("createNative")));
    }

    private void batch(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null || !SpringDataTypes.receiver(receiver)) {
            return;
        }
        ClassOrInterfaceDeclaration contract = RepositoryEntities.repositoryOf(receiver, mappings.classes()).orElse(null);
        if (contract != null && !contract.getMethodsByName(call.getNameAsString()).isEmpty()) {
            return;
        }
        RepositoryEntities.entityOf(receiver, mappings.classes()).ifPresent(entity -> check(call, entity, false));
    }

    private void declaredQuery(MethodDeclaration method) {
        AnnotationExpr query = Queries.find(method).orElse(null);
        if (query == null || !AnnotationOrigin.matches(query, "org.springframework.data.jpa.repository")) {
            return;
        }
        String text = Queries.text(query).orElse("");
        if (text.contains("#{#entityName}")) {
            ClassOrInterfaceDeclaration entity = method.findAncestor(ClassOrInterfaceDeclaration.class)
                    .flatMap(repo -> RepositoryEntities.entityOf(repo, mappings.classes())).orElse(null);
            if (entity == null) {
                return;
            }
            text = text.replace("#{#entityName}", HibernateMappings.jpa(entity, "Entity")
                    .map(annotation -> mappings.stringOr(annotation, "name", entity.getNameAsString())).orElse(""));
        }
        statement(query, text, Queries.isNative(query));
    }

    private void statement(Node site, String text, boolean nativeQuery) {
        if (!text.stripLeading().regionMatches(true, 0, "delete", 0, 6)) {
            return;
        }
        if (nativeQuery) {
            SqlTokens sql = SqlTokens.parse(text);
            if (!sql.singleStatement() || !sql.is(0, "delete") || !sql.is(1, "from") || !sql.identifier(2)
                    || sql.is(3, ".")) {
                return;
            }
            ClassOrInterfaceDeclaration target = mappings.byTable(sql.name(2)).orElse(null);
            if (target != null) {
                check(site, target, true);
            }
        } else {
            OrmCalls.root(text, mappings, true).ifPresent(entity -> check(site, entity, false));
        }
    }

    private void check(Node site, ClassOrInterfaceDeclaration target, boolean nativeQuery) {
        boolean builtin = HibernateMappings.hibernate(target, "SoftDelete").isPresent();
        if (builtin ? !nativeQuery : SoftDeleteVisibility.change(target, mappings) == null) {
            return;
        }
        scan.report(site, "Массовое удаление " + target.getNameAsString() + " обходит "
                + (builtin ? "@SoftDelete" : "@SQLDelete")
                + ". Проверьте, допустимо ли физическое удаление. Для сохранения истории обновите признак удаления.");
    }
}
