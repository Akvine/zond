package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalPresence;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class OptionalOrElseCallRule extends AbstractRule implements ProjectRule {
    private static final String OR_ELSE = "orElse";
    private static final Set<String> EMPTY_CONTAINERS = Set.of("ArrayList", "LinkedList", "HashSet",
            "LinkedHashSet", "HashMap", "LinkedHashMap", "TreeMap", "TreeSet", "Date");
    private static final String ELEMENT_READ = "get";
    // Имя начинается с глагола - метод что-то ищет, создает или считает
    private static final Pattern ACTION = Pattern.compile(
            "^(get|find|load|fetch|read|query|search|select|create|build|make|new|generate|compute|calculate|calc|resolve"
                    + "|parse|request|call|send|execute|run|count|sum|collect|convert|transform|copy|clone|sort|list"
                    + "|scan|open|connect|download|upload|save|delete|update|insert|next|random|now|current|default"
                    + "|empty|of|from|to|as|with)([A-Z_].*)?$");

    // getName(), isActive(), toString()
    private static final Pattern GETTER = Pattern.compile("^(get|is)[A-Z].*|^toString$");

    // Дешевые вызовы, которые ничего не вычисляют: Collections.emptyList(), List.of(), Optional.empty()
    private static final Set<String> CHEAP_SOURCES = Set.of(
            "Collections", "List", "Set", "Map", "Optional", "BigDecimal", "String", "Boolean", "Integer", "Long");

    @Override
    public String code() {
        return RuleCodes.OPTIONAL_OR_ELSE_CALL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет лишнее вычисление запасного значения перед проверкой Optional.orElse()";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        FallbackWork work = new FallbackWork(sources);
        List<Violation> result = new ArrayList<>();
        for (SourceFile source : sources) {
            OptionalPresence presence = new OptionalPresence(source);
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!call.getNameAsString().equals(OR_ELSE) || call.getArguments().size() != 1
                        || call.getScope().isEmpty() || call.getArgument(0).isLiteralExpr() || !FallbackWork.active(call)) {
                    continue;
                }
                Expression optional = Nodes.unwrap(call.getScope().orElseThrow());
                Expression value = FallbackWork.value(call, 0);
                if (value.isLiteralExpr() || value.isNameExpr() || value.isFieldAccessExpr()
                        || !FallbackConditions.possibleOptional(optional) || FallbackConditions.empty(call, optional, presence)
                        || FallbackConditions.guardedOptional(value, optional, presence)) {
                    continue;
                }
                FallbackWork.Work costly = work.eager(value,
                        node -> FallbackConditions.guardedOptional(node, optional, presence));
                if (costly != null) {
                    result.add(expensive(source, call, costly));
                } else if (isComputed(value)) {
                    result.add(computation(source, call, value));
                }
            }
        }
        return result;
    }

    public Violation expensive(SourceFile source, MethodCallExpr call, FallbackWork.Work cost) {
        Violation risk = violation(source, call.getName(), "Перед orElse выполняется " + cost.operation()
                + " даже при наличии значения в Optional. Для запасного результата используйте orElseGet."
                + " Сохраните обязательные побочные эффекты и обработку исключений.")
                .withLevel(ErrorLevel.MAJOR).withConfidence(Confidence.PROBABLE);
        return cost.explain(risk, "проверка наличия значения в Optional", explainPaths());
    }

    public Violation computation(SourceFile source, MethodCallExpr call, Expression value) {
        Violation risk = violation(source, call.getName(), "Аргумент orElse вычисляется даже при наличии значения в Optional."
                + " Если он нужен только в пустой ветке, рассмотрите orElseGet(() -> ...).");
        if (value instanceof ObjectCreationExpr creation && creation.getArguments().isEmpty()
                && EMPTY_CONTAINERS.contains(creation.getType().getNameAsString())
                && LibraryTypes.compatible(creation.getType(), "java.util." + creation.getType().getNameAsString())
                && !Loops.isRepeated(call)) {
            return risk.withLevel(ErrorLevel.INFO).withConfidence(Confidence.SUSPICION);
        }
        return risk;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    /**
     * Чтение готового значения: элемент по номеру или ключу (items.get(0), DEFAULTS.get(key)), свойство записи или
     * перечисления (stage.line(), flag.name()) и их цепочка. Метод с глаголом в имени (findDefault(), create())
     * и вызов своего метода без получателя остаются вычислением
     */
    public boolean isCheapRead(MethodCallExpr call) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        if (scope == null) {
            return false;
        }
        boolean cheapScope = scope.isNameExpr() || scope.isFieldAccessExpr() || scope.isThisExpr()
                || scope.isMethodCallExpr() && isCheapRead(scope.asMethodCallExpr());
        boolean property = call.getArguments().isEmpty() && !ACTION.matcher(call.getNameAsString()).matches();
        return cheapScope && (property || isElementRead(call));
    }

    // items.get(0), DEFAULTS.get(key)
    public boolean isElementRead(MethodCallExpr call) {
        return ELEMENT_READ.equals(call.getNameAsString()) && call.getArguments().size() == 1
                && (call.getArgument(0).isLiteralExpr() || call.getArgument(0).isNameExpr());
    }

    // Вызов метода или создание объекта, кроме заведомо дешевых фабрик
    public boolean isComputed(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        if (value.isObjectCreationExpr()) {
            return true;
        }
        if (!value.isMethodCallExpr()) {
            return false;
        }

        // Геттер без аргументов просто читает поле - вычислением его считать незачем
        MethodCallExpr call = value.asMethodCallExpr();
        if (call.getArguments().isEmpty() && GETTER.matcher(call.getNameAsString()).matches() || isCheapRead(call)) {
            return false;
        }
        return call.getScope()
                .filter(scope -> CHEAP_SOURCES.stream().anyMatch(type -> MethodCalls.isType(scope, type)))
                .isEmpty();
    }
}
