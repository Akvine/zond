package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class MessageSchemaBreakingChangeRule extends EnterpriseRule {
    public MessageSchemaBreakingChangeRule() {
        super(RuleCodes.MESSAGE_SCHEMA_BREAKING_CHANGE_RULE_CODE,
                "В новой версии record сообщения удалено поле или изменён его тип",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        Map<String, Map<Long, RecordDeclaration>> schemas = new LinkedHashMap<>();
        Pattern version = Pattern.compile("(.+(?:Message|Event|Command|Payload))V(\\d+)");
        for (SourceFile f : scan.context().sources()) {
            for (RecordDeclaration r : f.nodesOf(RecordDeclaration.class)) {
                Matcher match = version.matcher(r.getNameAsString());
                if (!match.matches()) {
                    continue;
                }
                String group = f.unit().getPackageDeclaration().map(p -> p.getNameAsString()).orElse("") + "." + match.group(1);
                schemas.computeIfAbsent(group, k -> new HashMap<>()).put(positive(match.group(2)), r);
            }
        }
        schemas.values()
                .forEach(
                        versions ->
                                versions.forEach(
                                        (v, current) -> {
                                            RecordDeclaration previous = versions.get(v - 1);
                                            if (previous == null || v <= 1) {
                                                return;
                                            }
                                            for (Parameter field : previous.getParameters()) {
                                                boolean compatible =
                                                        current.getParameters().stream()
                                                                .anyMatch(
                                                                        p ->
                                                                                (p.getNameAsString()
                                                                                                        .equals(
                                                                                                                field
                                                                                                                        .getNameAsString())
                                                                                                || annotation(
                                                                                                                p,
                                                                                                                "JsonAlias",
                                                                                                                "value")
                                                                                                        .equals(
                                                                                                                field
                                                                                                                        .getNameAsString()))
                                                                                        && p.getTypeAsString()
                                                                                                .equals(
                                                                                                        field
                                                                                                                .getTypeAsString()));
                                                if (!compatible) {
                                                    scan.report(
                                                            current,
                                                            "Проверьте совместимость с "
                                                                    + previous.getNameAsString()
                                                                    + ", прежнее поле "
                                                                    + field.getTypeAsString()
                                                                    + " "
                                                                    + field.getNameAsString());
                                                }
                                            }
                                        }));
    }
}
