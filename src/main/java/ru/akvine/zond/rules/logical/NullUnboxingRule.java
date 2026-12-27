package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class NullUnboxingRule extends AbstractRule implements ProjectRule {
    private static final String BOOLEAN = "Boolean";
    // Вызовы с запасным значением последним аргументом: orElse(false), getOrDefault(key, true)
    private static final Set<String> FALLBACK_METHODS =
            Set.of("orElse", "getOrDefault", "defaultIfNull", "requireNonNullElse", "firstNonNull");
    // Вызовы, которые возвращают примитив boolean либо Boolean, не бывающий null
    private static final Set<String> PRIMITIVE_RESULTS = Set.of(
            "parseBoolean", "booleanValue", "equals", "equalsIgnoreCase", "isEmpty", "isBlank", "contains", "containsKey",
            "isPresent", "matches", "startsWith", "endsWith", "anyMatch", "allMatch", "noneMatch", "exists", "isTrue",
            "isFalse", "toBoolean");
    private static final String VALUE = "Value";
    private static final String EMPTY_DEFAULT = ":}";
    private static final Set<BinaryExpr.Operator> COMPARISONS = Set.of(
            BinaryExpr.Operator.EQUALS, BinaryExpr.Operator.NOT_EQUALS, BinaryExpr.Operator.LESS,
            BinaryExpr.Operator.LESS_EQUALS, BinaryExpr.Operator.GREATER, BinaryExpr.Operator.GREATER_EQUALS,
            BinaryExpr.Operator.AND, BinaryExpr.Operator.OR);

    @Override
    public String code() {
        return RuleCodes.NULL_UNBOXING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет Boolean в условии без проверки на null";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        CallValueContracts contracts = new CallValueContracts(files, "Boolean", this::isPrimitiveBoolean);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile file : files) {
            Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
            for (NameExpr name : file.nodesOf(NameExpr.class)) {
                if (!isUsedAsCondition(name) || !isNullableBoolean(name) || TestClasses.isInside(name)
                        || BooleanFlow.nonNull(name, contracts::nonNull)) {
                    continue;
                }
                Node declaration = LocalTypes.findDeclaration(name).orElseThrow();
                if ((declaration.getParentNode().orElse(null) instanceof FieldDeclaration && isAssignedNonNull(name))
                        || !reported.add(declaration)) {
                    continue;
                }
                if (contracts.suppliedByCallers(name)) {
                    if (declaration.getParentNode().orElse(null) instanceof MethodDeclaration method && method.isProtected()) {
                        violations.add(violation(file, name,
                                "Boolean '" + name.getNameAsString() + "' распаковывается в защищённом методе."
                                        + " Все найденные вызовы передают ненулевое значение. Проверьте контракт"
                                        + " внешних наследников, если метод открыт для расширения.")
                                .withLevel(ErrorLevel.INFO).withConfidence(Confidence.SUSPICION)
                                .withEvidence(FindingEvidence.at(name, FindingEvidence.Kind.RULE, List.of())));
                    }
                    continue;
                }
                violations.add(violation(file, name,
                        "Boolean '" + name.getNameAsString() + "' в условии распаковывается в boolean: если в нем"
                                + " null, будет NullPointerException. Используйте Boolean.TRUE.equals("
                                + name.getNameAsString() + ") либо примитивный boolean")
                        .withEvidence(FindingEvidence.at(name, FindingEvidence.Kind.RULE, List.of())));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // if (flag), while (flag), flag ? a : b, !flag, flag && other
    private boolean isUsedAsCondition(NameExpr name) {
        Node parent = name.getParentNode().orElse(null);
        if (parent instanceof IfStmt branch) {
            return branch.getCondition() == name;
        }
        if (parent instanceof WhileStmt loop) {
            return loop.getCondition() == name;
        }
        if (parent instanceof ConditionalExpr ternary) {
            return ternary.getCondition() == name;
        }
        if (parent instanceof UnaryExpr unary) {
            return unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
        }
        return parent instanceof BinaryExpr binary
                && (binary.getOperator() == BinaryExpr.Operator.AND || binary.getOperator() == BinaryExpr.Operator.OR);
    }

    /**
     * {@code @Value("${redis.cluster-on}") Boolean isCluster}: без свойства приложение не запустится, а значение
     * по умолчанию задано явно. null бывает только при пустом значении по умолчанию: {@code ${flag:}}
     */
    private boolean isInjectedProperty(Node declaration) {
        Optional<AnnotationExpr> value = declaration instanceof Parameter parameter
                ? parameter.getAnnotationByName(VALUE)
                : declaration.getParentNode()
                .filter(parent -> parent instanceof FieldDeclaration)
                .flatMap(parent -> ((FieldDeclaration) parent).getAnnotationByName(VALUE));
        return value.isPresent() && !value.get().toString().contains(EMPTY_DEFAULT);
    }

    // active = isActive(ts); if (!active): последнее присваивание перед условием дало значение, которое не бывает null
    private boolean isAssignedNonNull(NameExpr name) {
        Optional<Node> method = Nodes.enclosingCallable(name);
        int position = name.getBegin().map(begin -> begin.line).orElse(0);
        Optional<Expression> last = method.stream()
                .flatMap(callable -> callable.findAll(AssignExpr.class).stream())
                .filter(assign -> assign.getOperator() == AssignExpr.Operator.ASSIGN)
                .filter(assign -> assign.getTarget().isNameExpr()
                        && assign.getTarget().asNameExpr().getNameAsString().equals(name.getNameAsString())
                        || assign.getTarget().isFieldAccessExpr() && assign.getTarget().asFieldAccessExpr().getScope().isThisExpr()
                        && assign.getTarget().asFieldAccessExpr().getNameAsString().equals(name.getNameAsString()))
                .filter(assign -> assign.getBegin().map(begin -> begin.line).orElse(Integer.MAX_VALUE) < position)
                // Присваивание в одной из веток if не обязательно выполнилось
                .filter(assign -> assign.findAncestor(BlockStmt.class).filter(block -> Nodes.isInside(name, block)).isPresent())
                .reduce((first, second) -> second)
                .map(AssignExpr::getValue);
        Optional<Expression> value = last.or(() -> LocalTypes.findDeclaration(name)
                .filter(declaration -> declaration instanceof VariableDeclarator)
                .flatMap(declaration -> ((VariableDeclarator) declaration).getInitializer()));
        return value.map(Nodes::unwrap).filter(this::isPrimitiveBoolean).isPresent();
    }

    // flag = a > b, flag = !other, flag = isActive(ts) с результатом boolean
    private boolean isPrimitiveBoolean(Expression value) {
        if (value instanceof NameExpr name && ConstantValues.evaluate(name).filter(Boolean.class::isInstance).isPresent()) {
            return true;
        }
        if (value.isFieldAccessExpr() && (value.toString().equals("Boolean.TRUE") || value.toString().equals("Boolean.FALSE"))
                && LocalTypes.findDeclaration(value.asFieldAccessExpr().getScope()).isEmpty()) {
            return true;
        }
        if (value.isCastExpr()) {
            return isPrimitiveBoolean(Nodes.unwrap(value.asCastExpr().getExpression()));
        }
        if (value.isBooleanLiteralExpr() || value.isInstanceOfExpr()) {
            return true;
        }
        if (value.isMethodCallExpr() && hasNonNullResult(value.asMethodCallExpr())) {
            return true;
        }
        if (value.isUnaryExpr()) {
            return value.asUnaryExpr().getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
        }
        if (value.isBinaryExpr()) {
            return COMPARISONS.contains(value.asBinaryExpr().getOperator());
        }
        if (value.isMethodCallExpr()) {
            MethodCallExpr call = value.asMethodCallExpr();
            Optional<MethodDeclaration> declaration = Types.declaration(call).or(() -> call.getScope().isPresent()
                    ? Optional.empty()
                    : call.findAncestor(ClassOrInterfaceDeclaration.class).flatMap(owner -> owner
                    .getMethodsByName(call.getNameAsString()).stream()
                    .filter(method -> method.getParameters().size() == call.getArguments().size())
                    .findFirst()));
            return declaration.filter(method -> method.getType().isPrimitiveType()).isPresent();
        }
        return false;
    }

    // optional.orElse(false), attributes.getOrDefault(KEY, false), Boolean.parseBoolean(text), a.equals(b):
    // у такого вызова есть запасное значение либо результат - примитив
    private boolean hasNonNullResult(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (FALLBACK_METHODS.contains(method)) {
            return !call.getArguments().isEmpty()
                    && Nodes.unwrap(call.getArgument(call.getArguments().size() - 1)).isBooleanLiteralExpr();
        }
        return PRIMITIVE_RESULTS.contains(method);
    }

    // Параметр, поле или переменная, объявленные как Boolean; переменная, которой сразу задан литерал, не null
    private boolean isNullableBoolean(NameExpr name) {
        Optional<Node> declaration = LocalTypes.findDeclaration(name);
        if (declaration.isEmpty() || LocalTypes.declaredType(declaration.get()).filter(BOOLEAN::equals).isEmpty()) {
            return false;
        }
        if (isInjectedProperty(declaration.get())) {
            return false;
        }
        if (declaration.get() instanceof Parameter parameter) {
            // Параметр лямбды без записанного типа - значение из Optional, Mono или потока: null туда не кладут
            return !parameter.getType().isUnknownType();
        }
        return declaration.get() instanceof VariableDeclarator;
    }
}
