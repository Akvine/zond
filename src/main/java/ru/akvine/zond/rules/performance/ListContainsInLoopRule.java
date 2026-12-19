package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CheckThenAdd;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class ListContainsInLoopRule extends AbstractRule {
    private static final String CONTAINS = "contains";
    private static final Set<String> LITERAL_FACTORIES = Set.of("of", "asList", "listOf");
    // map.values().contains(x) и map.containsValue(x): значения Map не индексированы, поиск по ним - перебор
    private static final String VALUES = "values";
    private static final String CONTAINS_VALUE = "containsValue";

    @Override
    public String code() {
        return RuleCodes.LIST_CONTAINS_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет List.contains(), map.values().contains() и map.containsValue() в цикле";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (call.getArguments().size() == 1 && isMapValueSearch(call)) {
                violations.add(violation(sourceFile, call,
                        "'" + call + "' в цикле: значения Map не индексированы, поиск по ним перебирает всю карту,"
                                + " в худшем случае это O(N×M). Сложите значения в HashSet перед циклом либо"
                                + " храните обратную карту"));
                continue;
            }
            if (!CONTAINS.equals(call.getNameAsString()) || call.getArguments().size() != 1 || call.getScope().isEmpty()) {
                continue;
            }

            Expression list = Nodes.unwrap(call.getScope().get());
            if (LinearSources.repeatedSource(call, list).isEmpty() || !LinearSources.isList(list)) {
                continue;
            }

            Optional<Node> declaration = LocalTypes.findDeclaration(list);
            // О проверке на повтор перед добавлением сообщает ContainsBeforeAddRule: там совет точнее -
            // проверять результат Set.add
            if (declaration.isPresent() && CheckThenAdd.addAfter(call).isEmpty()
                    && !isBuiltFromVarargs(declaration.get())) {
                violations.add(violation(sourceFile, call,
                        "'" + call + "' в цикле: поиск по списку линейный, в худшем случае это O(N×M)."
                                + " Сложите элементы в HashSet перед циклом"));
            }
        }
        return violations;
    }

    // map.values().contains(x), map.containsValue(x) в цикле - у карты, объявленной до него
    private boolean isMapValueSearch(MethodCallExpr call) {
        Optional<Expression> map;
        if (CONTAINS_VALUE.equals(call.getNameAsString())) {
            map = call.getScope();
        } else if (CONTAINS.equals(call.getNameAsString())) {
            map = call.getScope().map(Nodes::unwrap)
                    .filter(scope -> scope.isMethodCallExpr() && VALUES.equals(scope.asMethodCallExpr().getNameAsString())
                            && scope.asMethodCallExpr().getArguments().isEmpty())
                    .flatMap(scope -> scope.asMethodCallExpr().getScope());
        } else {
            return false;
        }
        if (map.isEmpty()) {
            return false;
        }
        return LinearSources.repeatedSource(call, Nodes.unwrap(map.get())).isPresent()
                && LinearSources.isMap(map.get());
    }

    // void copy(Object bean, String... ignored) { List<String> skip = new ArrayList<>(Arrays.asList(ignored)); ... }:
    // элементы перечисляют прямо в вызове метода, их единицы
    private boolean isBuiltFromVarargs(Node declaration) {
        if (!(declaration instanceof VariableDeclarator variable) || variable.getInitializer().isEmpty()) {
            return false;
        }
        Expression initializer = Nodes.unwrap(variable.getInitializer().get());
        if (initializer.isObjectCreationExpr() && initializer.asObjectCreationExpr().getArguments().size() == 1) {
            initializer = Nodes.unwrap(initializer.asObjectCreationExpr().getArgument(0));
        }
        if (!initializer.isMethodCallExpr() || initializer.asMethodCallExpr().getArguments().size() != 1
                || !LITERAL_FACTORIES.contains(initializer.asMethodCallExpr().getNameAsString())) {
            return false;
        }
        Expression source = Nodes.unwrap(initializer.asMethodCallExpr().getArgument(0));
        return source.isNameExpr() && LocalTypes.findDeclaration(source)
                .filter(found -> found instanceof Parameter parameter && parameter.isVarArgs())
                .isPresent();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
