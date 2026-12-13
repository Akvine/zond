package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ReactiveMapInsteadOfFlatMapRule extends EnterpriseRule {
    private static final Pattern NESTED = Pattern.compile("(Mono|Flux)<(Mono|Flux)<.*");

    public ReactiveMapInsteadOfFlatMapRule() {
        super(RuleCodes.REACTIVE_MAP_INSTEAD_OF_FLAT_MAP_RULE_CODE,
                "Оператор map создаёт вложенный Publisher, который не разворачивается",
                ErrorLevel.MAJOR, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("map").filter(c -> c.getArguments().size() == 1 && c.getArgument(0).isLambdaExpr())
                .filter(c -> c.getScope().filter(v -> v instanceof MethodCallExpr source
                        && named(source, "stream", "parallelStream", "findFirst", "findAny")).isEmpty())
                .filter(c -> ReactiveFacts.onPublisher(scan, c))
                .filter(c -> c.getArgument(0).asLambdaExpr().getExpressionBody().filter(v -> ReactiveFacts.publisher(scan, v)).isPresent())
                .filter(c -> c.findAncestor(MethodCallExpr.class, outer -> named(outer, "flatMap", "concatMap", "flatMapMany", "merge")).isEmpty())
                .filter(c -> method(c).filter(m -> NESTED.matcher(m.getTypeAsString()).matches()).isEmpty())
                .forEach(c -> scan.report(c, "Проверьте, следует ли применить flatMap для выполнения внутренней операции"));
    }
}
