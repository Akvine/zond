package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.PersistenceFacts;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;

import java.util.List;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class NonUniqueSingleResultRule extends EnterpriseRule {
    private static final Pattern FIND = Pattern.compile("findBy[A-Z][a-zA-Z0-9]*");

    public NonUniqueSingleResultRule() {
        super(RuleCodes.NON_UNIQUE_SINGLE_RESULT_RULE_CODE,
                "Запрос одной сущности по колонке без ограничения уникальности",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods().filter(m -> FIND.matcher(m.getNameAsString()).matches()
                && m.getParameters().size() == 1 && Queries.find(m).isEmpty()).forEach(m ->
                PersistenceFacts.entity(scan, m).filter(e -> m.getTypeAsString().equals(e.getNameAsString())
                        || m.getTypeAsString().equals("Optional<" + e.getNameAsString() + ">"))
                        .ifPresent(e -> PersistenceFacts.table(scan, e).ifPresent(t ->
                                EntityMapping.fields(e, scan.classes()).stream()
                                        .filter(f -> m.getNameAsString().equalsIgnoreCase("findBy" + f.variable().getNameAsString()))
                                        .filter(f -> !Annotations.has(f.field(), "Id") && !"true".equals(annotation(f.field(), "Column", "unique")))
                                        .filter(f -> t.find(f.column()).isPresent() && !t.isUnique(List.of(f.column())))
                                        .forEach(f -> scan.report(m, "Миграции не гарантируют уникальность " + t.name() + "." + f.column())))));
    }
}
