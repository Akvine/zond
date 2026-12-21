package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DerivedQueries;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Связь проверяют по её id, а при вставке копируют в отдельный уникальный столбец другой ключ той же записи. */
public final class RelatedUniqueKeys {
    private static final Set<String> RELATIONS = Set.of("OneToOne", "ManyToOne", "JoinColumn");

    private RelatedUniqueKeys() {
    }

    public record Copy(String column, boolean required) {
    }

    public static Optional<Copy> detect(MethodCallExpr check, MethodCallExpr save, List<String> properties,
                                        ClassOrInterfaceDeclaration entity, DerivedQueries.EntityFields entities,
                                        DbSchema schema, DbSchema.Table table) {
        if (properties.size() != 1 || check.getArguments().size() != 1 || save.getArguments().size() != 1) {
            return Optional.empty();
        }
        String property = properties.getFirst();
        EntityMapping.MappedField link = entities.forEntity(entity).fieldOf(property).orElse(null);
        if (link == null || !property.equals(link.variable().getNameAsString() + "Id")
                || !Annotations.hasAny(link.field(), RELATIONS)) {
            return Optional.empty();
        }
        VariableDeclarator record = LocalTypes.stableLocal(save.getArgument(0)).orElse(null);
        Expression argument = check.getArgument(0);
        Expression id = LocalTypes.stableLocal(argument).flatMap(VariableDeclarator::getInitializer).orElse(argument);
        if (record == null || !(id instanceof MethodCallExpr getter) || !getter.getNameAsString().equals("getId")
                || !getter.getArguments().isEmpty() || getter.getScope().isEmpty()) {
            return Optional.empty();
        }
        VariableDeclarator related = LocalTypes.stableLocal(getter.getScope().get()).orElse(null);
        if (related == null || !related.getType().isClassOrInterfaceType()
                || !related.getType().asString().equals(link.variable().getType().asString())) {
            return Optional.empty();
        }
        ClassOrInterfaceDeclaration owner = entities.classes().resolve(related.getType().asClassOrInterfaceType()).orElse(null);
        if (owner == null || !DirectProperties.directGetter(owner, "id", "getId")
                || !unchanged(record, save) || !unchangedKeys(related, check, save)) {
            return Optional.empty();
        }
        DbSchema.Table source = EntityMapping.tableName(owner, entities.classes())
                .flatMap(schema.visibleFrom(owner)::find).filter(t -> !t.isOpaque() && !t.isAmbiguous()).orElse(null);
        if (source == null) {
            return Optional.empty();
        }
        return chain(record, related, link, entity, owner, entities, table, source);
    }

    private static Optional<Copy> chain(VariableDeclarator record, VariableDeclarator related, EntityMapping.MappedField link,
                                         ClassOrInterfaceDeclaration entity, ClassOrInterfaceDeclaration owner,
                                         DerivedQueries.EntityFields entities, DbSchema.Table table, DbSchema.Table source) {
        Expression current = record.getInitializer().orElse(null);
        String relation = link.variable().getNameAsString();
        boolean bound = false;
        Set<String> written = new HashSet<>();
        Copy copy = null;
        while (current instanceof MethodCallExpr setter && setter.getArguments().size() == 1
                && setter.getNameAsString().startsWith("set") && setter.getNameAsString().length() > 3) {
            String name = setter.getNameAsString();
            String target = Character.toLowerCase(name.charAt(3)) + name.substring(4);
            Expression value = setter.getArgument(0);
            if (!written.add(target) || !DirectProperties.simpleAccessors(entity, target)) {
                return Optional.empty();
            }
            if (relation.equals(target)) {
                if (LocalTypes.findDeclaration(value).orElse(null) != related) {
                    return Optional.empty();
                }
                bound = true;
            } else if (value instanceof MethodCallExpr read && read.getNameAsString().startsWith("get")
                    && read.getNameAsString().length() > 3 && read.getArguments().isEmpty()
                    && read.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == related) {
                String original = Character.toLowerCase(read.getNameAsString().charAt(3)) + read.getNameAsString().substring(4);
                EntityMapping.MappedField key = entities.forEntity(owner).fieldOf(original).orElse(null);
                EntityMapping.MappedField field = entities.forEntity(entity).fieldOf(target).orElse(null);
                if (key != null && field != null && DirectProperties.directGetter(owner, original, read.getNameAsString())
                        && source.isUnique(List.of(key.column())) && table.isUnique(List.of(field.column()))) {
                    copy = new Copy(field.column(), source.guaranteesDistinct(List.of(key.column()))
                            || table.guaranteesDistinct(List.of(field.column())));
                }
            }
            current = setter.getScope().orElse(null);
        }
        if (bound && current instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()
                && creation.getType().getNameAsString().equals(entity.getNameAsString())) {
            return Optional.ofNullable(copy);
        }
        return Optional.empty();
    }

    private static boolean unchanged(VariableDeclarator record, MethodCallExpr save) {
        return save.getBegin().flatMap(end -> Nodes.enclosingCallable(save).filter(body -> body.findFirst(NameExpr.class, reference ->
                reference != save.getArgument(0) && record.getNameAsString().equals(reference.getNameAsString())
                        && LocalTypes.findDeclaration(reference).orElse(null) == record
                        && reference.getBegin().map(at -> at.isBefore(end)).orElse(true))
                .isEmpty())).isPresent();
    }

    private static boolean unchangedKeys(VariableDeclarator related, MethodCallExpr check, MethodCallExpr save) {
        return save.getBegin().flatMap(end -> Nodes.enclosingCallable(check).filter(body -> body.findFirst(MethodCallExpr.class, call ->
                call.getNameAsString().startsWith("set") && call.getScope().flatMap(LocalTypes::findDeclaration)
                        .orElse(null) == related && call.getBegin().map(at -> at.isBefore(end)).orElse(true))
                .isEmpty())).isPresent();
    }
}
