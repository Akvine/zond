package ru.akvine.zond.rules.logical;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.PersistenceFacts;
import ru.akvine.zond.rules.support.Review;

@Component
public class MigrationEntityLengthMismatchRule extends EnterpriseRule {
    public MigrationEntityLengthMismatchRule() {
        super(
                RuleCodes.MIGRATION_ENTITY_LENGTH_MISMATCH_RULE_CODE,
                "DTO допускает более длинную строку, чем колонка назначения по миграциям",
                ErrorLevel.MAJOR,
                ErrorType.LOGICAL,
                Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        for (ClassOrInterfaceDeclaration entity : scan.classes().all()) {
            if (!Annotations.has(entity, "Entity")) {
                continue;
            }
            PersistenceFacts.table(scan, entity).ifPresent(table -> {
                for (EntityMapping.MappedField f : EntityMapping.fields(entity, scan.classes())) {
                    if (!f.variable().getTypeAsString().equals("String")) {
                        continue;
                    }
                    Integer limit =
                            table.find(f.column()).map(DbSchema.Column::length).orElse(null);
                    if (limit == null) {
                        continue;
                    }
                    String name = f.variable().getNameAsString();
                    if (name.isEmpty()) {
                        continue;
                    }
                    String setter = "set" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
                    scan.calls(setter)
                            .filter(c -> receiverType(c).equals(entity.getNameAsString())
                                    && c.getArguments().size() == 1
                                    && c.getArgument(0).isMethodCallExpr())
                            .forEach(c -> checkInput(scan, c, table.name() + "." + f.column(), limit));
                }
            });
        }
    }

    private void checkInput(Review scan, MethodCallExpr c, String column, int limit) {
        MethodCallExpr getter = c.getArgument(0).asMethodCallExpr();
        if (!getter.getNameAsString().startsWith("get")
                || !getter.getArguments().isEmpty()) {
            return;
        }
        String field =
                java.beans.Introspector.decapitalize(getter.getNameAsString().substring(3));
        scan.classes()
                .find(receiverType(getter))
                .filter(t -> !Annotations.has(t, "Entity"))
                .flatMap(t -> t.getFieldByName(field))
                .flatMap(f -> Annotations.find(f, Set.of("Size", "Length")))
                .map(a -> positive(member(a, "max")))
                .filter(max -> max > limit)
                .ifPresent(max -> scan.report(
                        c, "Максимальная длина " + field + " — " + max + ", предел " + column + " — " + limit));
    }
}
