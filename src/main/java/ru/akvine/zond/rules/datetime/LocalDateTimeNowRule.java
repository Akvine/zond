package ru.akvine.zond.rules.datetime;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class LocalDateTimeNowRule implements Rule {
    private static final String JAVA_TIME = "java.time.LocalDateTime";
    private static final String JODA_TIME = "org.joda.time.LocalDateTime";
    private static final String NOW = "now";
    // Текст, местная дата и время, явное указание пояса: так значение не сравнивают с метками других серверов
    private static final Set<String> LOCAL_READS = Set.of(
            "format", "toString", "toLocalDate", "toLocalTime", "atZone", "atOffset", "toInstant", "toEpochSecond");
    private static final String GETTER_PREFIX = "get";
    private static final Pattern ADJUSTMENT = Pattern.compile("(plus|minus|with)\\w*|truncatedTo");
    // formatter.format(now), DateUtils.formatLocalDateTime(now), log.info("...", now), builder.append(now)
    private static final Pattern TEXT_CONSUMER = Pattern.compile(
            "format\\w*|print\\w*|append|valueOf|trace|debug|info|warn|error");
    private static final int MAX_VARIABLE_HOPS = 1;

    @Override
    public String name() {
        return getClass().getSimpleName();
    }

    @Override
    public String code() {
        return RuleCodes.LOCAL_DATE_TIME_NOW_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет LocalDateTime.now() для временных меток вместо типов с часовым поясом";
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // now(zone) и now(clock) не трогаем: там пояс выбран явно
        List<MethodCallExpr> calls = sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> NOW.equals(call.getNameAsString()) && call.getArguments().isEmpty())
                .filter(call -> MethodCalls.isStaticCallOn(call, JAVA_TIME)
                        || MethodCalls.isStaticCallOn(call, JODA_TIME))
                .toList();
        if (calls.isEmpty()) {
            return List.of();
        }
        // Как хранить время, решают один раз на проект: десяток одинаковых находок в файле ничего не добавляет
        // к одной. Показываем одно место и число остальных. Время, которое сохраняют, сравнивают или отдают дальше,
        // важнее времени, которое тут же превращают в текст: показываем его, если оно в файле есть
        Optional<MethodCallExpr> kept = calls.stream().filter(call -> !isLocalUse(call, MAX_VARIABLE_HOPS)).findFirst();
        MethodCallExpr shown = kept.orElse(calls.get(0));
        String others = calls.size() > 1 ? " (в этом файле еще " + (calls.size() - 1) + " таких мест)" : "";
        boolean test = ExecutionSources.test(sourceFile);
        Violation violation = new Violation(
                errorLevel(),
                errorType(),
                code(),
                name(),
                sourceFile.path(),
                shown.getBegin().map(position -> position.line).orElse(0),
                message(shown, test, kept.isPresent()) + others);
        return List.of(kept.isPresent() && !test ? violation : violation.withConfidence(Confidence.SUSPICION));
    }

    private String message(MethodCallExpr shown, boolean test, boolean stored) {
        if (test) {
            return "LocalDateTime.now() в тесте зависит от системных часов и пояса."
                    + " Для повторяемых проверок сроков задайте фиксированное время";
        }
        if (!stored) {
            if (parentOf(shown) instanceof MethodCallExpr call
                    && Set.of("atZone", "atOffset", "toEpochSecond", "toInstant").contains(call.getNameAsString())) {
                return "LocalDateTime.now() сначала теряет смещение системного пояса."
                        + " При последующем преобразовании в момент проверьте неоднозначность времени"
                        + " при переводе часов. Для текущего момента можно использовать Instant.now()";
            }
            return "LocalDateTime.now() для местной даты или текста зависит от пояса сервера."
                    + " Если нужен конкретный пояс, укажите его при получении времени";
        }
        return "LocalDateTime.now() для временной метки: значение берётся в часовом поясе сервера и не хранит его."
                + " Если важен момент времени, используйте Instant, ZonedDateTime или OffsetDateTime";
    }

    /**
     * Значение никуда не сохраняют и ни с чем не сравнивают: из него тут же делают текст (format, склейка строк,
     * сообщение лога), берут местную дату либо поля (toLocalDate, getHour) или сами приписывают пояс (atZone).
     * LocalDateTime now = LocalDateTime.now(): смотрим, что делают с переменной
     */
    private boolean isLocalUse(Expression value, int hops) {
        Expression current = value;
        Node parent = parentOf(current);
        // LocalDateTime.now().minusDays(1).truncatedTo(DAYS).format(...)
        while (parent instanceof MethodCallExpr next && isScopeOf(next, current)) {
            String method = next.getNameAsString();
            if (LOCAL_READS.contains(method) || method.startsWith(GETTER_PREFIX)) {
                return true;
            }
            if (!ADJUSTMENT.matcher(method).matches()) {
                return false;
            }
            current = next;
            parent = parentOf(current);
        }
        if (parent instanceof VariableDeclarator variable && hops > 0
                && variable.getParentNode().filter(VariableDeclarationExpr.class::isInstance).isPresent()) {
            String name = variable.getNameAsString();
            return Nodes.enclosingCallable(variable)
                    .map(callable -> callable.findAll(NameExpr.class).stream()
                            .filter(usage -> usage.getNameAsString().equals(name))
                            .filter(usage -> LocalTypes.findDeclaration(usage).filter(found -> found == variable).isPresent())
                            .allMatch(usage -> isLocalUse(usage, hops - 1)))
                    .orElse(false);
        }
        Expression argument = current;
        if (parent instanceof BinaryExpr concatenation) {
            return concatenation.getOperator() == BinaryExpr.Operator.PLUS
                    && concatenation.findFirst(StringLiteralExpr.class).isPresent();
        }
        return parent instanceof MethodCallExpr consumer && TEXT_CONSUMER.matcher(consumer.getNameAsString()).matches()
                && consumer.getArguments().stream().anyMatch(passed -> Nodes.unwrap(passed) == argument);
    }

    private boolean isScopeOf(MethodCallExpr call, Expression value) {
        return call.getScope().map(Nodes::unwrap).filter(scope -> scope == value).isPresent();
    }

    private Node parentOf(Node node) {
        Node parent = node.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        return parent;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.DATE_AND_TIME;
    }
}
