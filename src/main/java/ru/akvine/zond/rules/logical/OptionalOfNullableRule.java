package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractNullInputRule;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NullInputs;

import java.util.List;
import java.util.Set;

@Component
public class OptionalOfNullableRule extends AbstractNullInputRule {
    private static final String OF = "of";
    private static final String MAP_GET = "get";
    private static final String MAP_SUFFIX = "Map";
    private static final String FIND_PREFIX = "find";

    // Резервный список для кода, где сигнатура зависимости недоступна.
    private static final Set<String> NULLABLE_METHODS = Set.of(
            "poll", "peek", "remove", "getProperty", "getenv", "getParameter", "getHeader", "getAttribute",
            "getResource", "getResourceAsStream", "getCause", "getFirstHeader", "getCookies");

    @Override
    protected Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.NULL_OPTIONAL_INPUT);
    }

    @Override
    public String code() {
        return RuleCodes.OPTIONAL_OF_NULLABLE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет Optional.of() от значения, которое может оказаться null";
    }

    @Override
    protected List<Violation> inspectCalls(List<SourceFile> files) {
        return files.stream().flatMap(file -> inspect(file).stream()).toList();
    }

    private List<Violation> inspect(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals(OF) && call.getArguments().size() == 1
                        && LibrarySymbols.on(call, "java.util.Optional") && !handled(call))
                .filter(call -> mayBeNull(call.getArgument(0)))
                .map(call -> violation(sourceFile, call,
                        "'" + call + "': аргумент может оказаться null, и вместо пустого Optional будет"
                                + " NullPointerException; используйте Optional.ofNullable(...)"))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // null, map.get(key), repository.findByName(...), System.getenv(...)
    private boolean mayBeNull(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        if (value.isNullLiteralExpr()) {
            return true;
        }
        if (!value.isMethodCallExpr() || value.asMethodCallExpr().getScope().isEmpty()) {
            return false;
        }

        MethodCallExpr call = value.asMethodCallExpr();
        String name = call.getNameAsString();
        if (isMapGet(call)) {
            return !NullInputs.knownMapping(call);
        }
        if (Set.of("findFirst", "findAny").contains(name) && call.getArguments().isEmpty()) {
            return false;
        }
        if (!NULLABLE_METHODS.contains(name) && !name.startsWith(FIND_PREFIX)) {
            return false;
        }
        return Types.resolve(call).filter(type -> type.isPrimitive() || type.isReferenceType()
                && type.asReferenceType().getQualifiedName().startsWith("java.util.Optional")).isEmpty();
    }

    // В Map отсутствие ключа само по себе даёт null. Для List нужен факт о содержимом ячейки.
    private boolean isMapGet(MethodCallExpr call) {
        return MAP_GET.equals(call.getNameAsString())
                && call.getArguments().size() == 1
                && call.getScope()
                .flatMap(LocalTypes::typeOf)
                .filter(type -> type.endsWith(MAP_SUFFIX))
                .isPresent();
    }
}
