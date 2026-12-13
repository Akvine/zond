package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;

import java.util.Locale;
import java.util.regex.Pattern;
import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ConditionalUpdateResultIgnoredRule extends EnterpriseRule {
    private static final Set<String> COUNTS = Set.of("int", "Integer", "long", "Long");
    private static final Pattern UPDATE =
            Pattern.compile("(?is)\\s*update\\s+.*\\bset\\b.*\\bwhere\\b.*\\band\\b.*");
    private static final Pattern GUARD =
            Pattern.compile("(?is).*\\b(status|state|version|balance|available|quantity|stock)\\b\\s*[=<>].*");

    public ConditionalUpdateResultIgnoredRule() {
        super(RuleCodes.CONDITIONAL_UPDATE_RESULT_IGNORED_RULE_CODE,
                "Пропущена проверка количества строк при условном изменении состояния",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods().filter(m -> Annotations.has(m, "Modifying"))
                .filter(m -> COUNTS.contains(m.getTypeAsString()))
                .filter(m -> conditional(Queries.find(m).flatMap(Queries::text).orElse("")))
                .forEach(m -> scan.graph().callsTo(m).stream().map(CallGraph.Call::site)
                        .filter(Evidence::discarded).forEach(c -> scan.report(c, "Проверьте случай, когда UPDATE изменил 0 строк")));
        scan.calls("update").filter(Evidence::discarded).filter(c -> receiverType(c).endsWith("JdbcTemplate"))
                .filter(c -> !c.getArguments().isEmpty() && conditional(literal(c.getArgument(0))))
                .forEach(c -> scan.report(c, "Проверьте случай, когда UPDATE изменил 0 строк"));
        scan.calls("executeUpdate", "executeLargeUpdate").filter(Evidence::discarded).filter(c ->
                c.getScope().map(v -> LocalTypes.findInitializer(v).orElse(v))
                        .filter(v -> v instanceof MethodCallExpr q
                                && named(q, "createQuery", "createNativeQuery", "prepareStatement")
                                && (entityManager(q) || receiverType(q).equals("Connection"))
                                && !q.getArguments().isEmpty() && conditional(literal(q.getArgument(0)))).isPresent())
                .forEach(c -> scan.report(c, "Проверьте случай, когда UPDATE изменил 0 строк"));
    }

    private boolean conditional(String sql) {
        return UPDATE.matcher(sql).matches()
                && GUARD.matcher(sql.substring(sql.toLowerCase(Locale.ROOT).indexOf("where"))).matches();
    }
}
