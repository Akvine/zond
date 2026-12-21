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
import ru.akvine.zond.rules.support.MethodCalls;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class ToMapWithoutMergeRule extends AbstractContextRule {
    private static final String COLLECTORS = "Collectors";
    private static final Set<String> TO_MAP_METHODS = Set.of("toMap", "toConcurrentMap", "toUnmodifiableMap");

    // toMap(keyMapper, valueMapper): третьим аргументом идет функция слияния
    private static final int ARGUMENTS_WITHOUT_MERGE = 2;
    private static final Set<String> IDENTIFIER_GETTERS = Set.of("getId", "getUuid", "id", "uuid");
    private static final Pattern OWN_IDENTIFIER = Pattern.compile("get(\\w+?)(Id|Uuid)");
    private static final Set<String> ENUM_KEYS = Set.of("name", "ordinal");
    private static final Pattern ENUM_SOURCE = Pattern.compile("\\.values\\(\\)|getEnumConstants\\(\\)|EnumSet\\.allOf");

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
        // Collectors.toMap(...) либо toMap(...) через статический импорт; mapper.toMap(a, b) сюда не попадает
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> TO_MAP_METHODS.contains(call.getNameAsString()))
                .filter(call -> call.getArguments().size() == ARGUMENTS_WITHOUT_MERGE)
                .filter(call -> call.getScope().map(scope -> MethodCalls.isType(scope, COLLECTORS)).orElse(true))
                // При запуске повтор ключа - ошибка настройки (два обработчика одного типа, два значения
                // перечисления с одним кодом): падение сразу и есть нужное поведение
                .filter(call -> !CodeContexts.isStartup(call))
                .filter(call -> !uniqueKey(call, keys))
                // Имена констант перечисления различны по определению: Arrays.stream(Type.values()), Enum::name
                .filter(call -> !(keyGetter(call).filter(ENUM_KEYS::contains).isPresent() && isOverEnumConstants(call)))
                .map(call -> report(sourceFile, call))
                .toList();
    }

    private boolean uniqueKey(MethodCallExpr collector, DatabaseStreamKeys keys) {
        Expression key = collector.getArgument(0);
        return StreamKeySource.of(collector)
                .filter(input -> input.uniqueByConstruction(key)
                        || StreamKeySource.getter(key).filter(getter -> keys.proves(input.source(), getter)).isPresent())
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

    private boolean isOverEnumConstants(MethodCallExpr toMap) {
        return toMap.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr)
                .flatMap(parent -> ((MethodCallExpr) parent).getScope())
                .filter(source -> ENUM_SOURCE.matcher(source.toString()).find())
                .isPresent();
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
