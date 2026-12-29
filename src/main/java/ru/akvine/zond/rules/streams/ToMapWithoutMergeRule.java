package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.NullInputs;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class ToMapWithoutMergeRule extends AbstractContextRule {
    private static final Set<String> TO_MAP_METHODS = Set.of("toMap", "toConcurrentMap", "toUnmodifiableMap");

    // toMap(keyMapper, valueMapper): третьим аргументом идет функция слияния
    private static final int ARGUMENTS_WITHOUT_MERGE = 2;
    private static final Set<String> IDENTIFIER_GETTERS = Set.of("getId", "getUuid", "id", "uuid");
    private static final Pattern OWN_IDENTIFIER = Pattern.compile("get(\\w+?)(Id|Uuid)");

    @Override
    public String code() {
        return RuleCodes.TO_MAP_WITHOUT_MERGE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет Collectors.toMap() без функции слияния для повторяющихся ключей";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        DatabaseStreamKeys keys = new DatabaseStreamKeys(context);
        return context.sources().stream().flatMap(file -> check(file, keys).stream()).toList();
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return check(sourceFile, new DatabaseStreamKeys(
                new ScanContext(sourceFile.path(), List.of(sourceFile), List.of(), List.of())));
    }

    private List<Violation> check(SourceFile sourceFile, DatabaseStreamKeys keys) {
        List<Violation> findings = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!TO_MAP_METHODS.contains(call.getNameAsString())
                    || call.getArguments().size() != ARGUMENTS_WITHOUT_MERGE || !NullInputs.collector(call)
                    || ConstantValues.isUnreachable(call, null) || StreamCardinality.unique(call)
                    || StreamUniqueness.proves(call) || IntegralStreamKeys.proves(call)) {
                continue;
            }
            StreamValues.Equality equality = ConstantStreamKeys.equality(call);
            if (equality == StreamValues.Equality.REPEATED) {
                findings.add(violation(sourceFile, call, call.getNameAsString()
                        + "(...) без функции слияния получает повторяющиеся ключи. При сборке карты возникнет"
                        + " IllegalStateException (Duplicate key). Устраните повтор или задайте функцию слияния.")
                        .confirmedBySyntax("В конечном потоке как минимум два элемента дают одинаковый ключ."));
            } else if (equality == StreamValues.Equality.UNKNOWN && !CodeContexts.isStartup(call)
                    && !uniqueDatabaseKey(call, keys)) {
                findings.add(report(sourceFile, call));
            }
        }
        return findings;
    }

    public boolean uniqueDatabaseKey(MethodCallExpr collector, DatabaseStreamKeys keys) {
        Expression key = collector.getArgument(0);
        return StreamKeySource.of(collector)
                .filter(input -> StreamKeySource.getter(key).filter(getter -> keys.proves(input, getter)).isPresent())
                .isPresent();
    }

    // Идентификатор у разных объектов разный: повтор возможен, только если в поток дважды попал один объект
    private Violation report(SourceFile sourceFile, MethodCallExpr call) {
        Violation violation = describe(sourceFile, call);
        return keyGetter(call).filter(IDENTIFIER_GETTERS::contains).isPresent() || isOwnIdentifier(call)
                ? violation.withConfidence(Confidence.SUSPICION)
                : violation;
    }

    // SysMenu::getMenuId, Order::getOrderUuid: идентификатор самого объекта, названный по его классу
    private boolean isOwnIdentifier(MethodCallExpr call) {
        Expression key = call.getArgument(0);
        if (!key.isMethodReferenceExpr()) {
            return false;
        }
        Matcher getter = OWN_IDENTIFIER.matcher(key.asMethodReferenceExpr().getIdentifier());
        String owner = key.asMethodReferenceExpr().getScope().toString().toLowerCase(Locale.ROOT);
        return getter.matches() && owner.endsWith(getter.group(1).toLowerCase(Locale.ROOT));
    }

    // Order::getId либо order -> order.getId()
    private Optional<String> keyGetter(MethodCallExpr call) {
        return StreamKeySource.getter(call.getArgument(0));
    }

    private Violation describe(SourceFile sourceFile, MethodCallExpr call) {
        return violation(sourceFile, call,
                call.getNameAsString() + "(...) без функции слияния: при повторении ключа возникнет"
                        + " IllegalStateException (Duplicate key). Проверьте уникальность ключей."
                        + " Если повторы допустимы, задайте правило слияния или используйте groupingBy");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.STREAM;
    }
}
