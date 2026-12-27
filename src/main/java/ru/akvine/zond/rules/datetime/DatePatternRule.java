package ru.akvine.zond.rules.datetime;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.time.TemporalTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class DatePatternRule extends AbstractRule {
    private static final String OF_PATTERN = "ofPattern";
    private static final String SIMPLE_DATE_FORMAT = "SimpleDateFormat";
    private static final Set<String> FORMAT_ANNOTATIONS = Set.of("JsonFormat", "DateTimeFormat");

    // Текст в одинарных кавычках выводится как есть и к полям шаблона не относится
    private static final Pattern QUOTED_TEXT = Pattern.compile("'[^']*'");

    @Override
    public String code() {
        return RuleCodes.DATE_PATTERN_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет ошибки в шаблонах дат: YYYY вместо yyyy, hh без a, DD вместо dd";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (StringLiteralExpr literal : sourceFile.nodesOf(StringLiteralExpr.class)) {
            if (!isDatePattern(literal)) {
                continue;
            }
            String pattern = QUOTED_TEXT.matcher(literal.asString()).replaceAll("");
            describeProblem(pattern).ifPresent(problem -> violations.add(violation(sourceFile, literal,
                    "Шаблон даты \"" + literal.asString() + "\": " + problem)));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.DATE_AND_TIME;
    }

    // DateTimeFormatter.ofPattern("..."), new SimpleDateFormat("..."), @JsonFormat(pattern = "...")
    private boolean isDatePattern(StringLiteralExpr literal) {
        Node parent = literal.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call) {
            return OF_PATTERN.equals(call.getNameAsString()) && !call.getArguments().isEmpty()
                    && call.getArgument(0) == literal && TemporalTypes.on(call, "java.time.format.DateTimeFormatter");
        }
        if (parent instanceof ObjectCreationExpr creation) {
            return SIMPLE_DATE_FORMAT.equals(creation.getType().getNameAsString())
                    && !creation.getArguments().isEmpty() && creation.getArgument(0) == literal
                    && TemporalTypes.is(creation, "java.text.SimpleDateFormat");
        }
        if (parent instanceof MemberValuePair pair) {
            if (!pair.getNameAsString().equals("pattern")) {
                return false;
            }
            parent = pair.getParentNode().orElse(null);
        }
        return parent instanceof AnnotationExpr annotation
                && FORMAT_ANNOTATIONS.contains(annotation.getName().getIdentifier());
    }

    private Optional<String> describeProblem(String pattern) {
        List<String> problems = new ArrayList<>();
        if (pattern.contains("Y") && (pattern.contains("M") || pattern.contains("L") || pattern.contains("d"))
                && (!pattern.contains("w") || pattern.contains("d") && pattern.contains("M"))) {
            problems.add("Y в YYYY задаёт недельный год, который на границе лет может отличаться от календарного. "
                    + "Для календарной даты используйте yyyy или uuuu в java.time");
        }
        if (pattern.contains("D") && (pattern.contains("M") || pattern.contains("L")) && !pattern.contains("d")) {
            problems.add("D задаёт день года. Для дня месяца используйте dd");
        }
        if ((pattern.contains("h") || pattern.contains("K")) && !pattern.contains("a") && !pattern.contains("B")
                && !pattern.contains("H") && !pattern.contains("k")) {
            problems.add("В 12-часовом формате без AM/PM время 15:00 и 03:00 неразличимо. Используйте HH или добавьте a");
        }
        return problems.isEmpty() ? Optional.empty() : Optional.of(String.join(". ", problems));
    }
}
