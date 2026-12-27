package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class InvertedNullBranchRule extends AbstractRule {
    private static final Set<String> STRING_TRANSFORMS = Set.of(
            "trim", "strip", "stripLeading", "stripTrailing", "toLowerCase", "toUpperCase", "substring", "repeat");
    private static final Set<String> NULLABLE = Set.of("Nullable", "CheckForNull");
    private static final Set<String> NON_NULL = Set.of("NonNull", "NotNull", "Nonnull");
    private static final Set<String> NULL_SAFE = Set.of("ofNullable", "valueOf", "toString", "isNull",
            "nonNull", "isBlank", "isEmpty", "singleton", "singletonList");

    @Override
    public String code() {
        return RuleCodes.INVERTED_NULL_BRANCH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет ветви, которые используют параметр для получения результата только при null";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (IfStmt branch : sourceFile.nodesOf(IfStmt.class)) {
            if (branch.getElseStmt().isEmpty() || !(Nodes.unwrap(branch.getCondition()) instanceof BinaryExpr test)
                    || test.getOperator() != BinaryExpr.Operator.EQUALS && test.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
                continue;
            }
            boolean onNull = test.getOperator() == BinaryExpr.Operator.EQUALS;
            Statement alternative = branch.getElseStmt().get();
            Outcome missing = outcome(onNull ? branch.getThenStmt() : alternative);
            Outcome present = outcome(onNull ? alternative : branch.getThenStmt());
            if (missing == null || present == null || !missing.sameTarget(present)
                    || !(missing.value() instanceof MethodCallExpr call)
                    || !(call.getScope().isEmpty() || call.getScope().get().isThisExpr())) {
                continue;
            }
            Expression variable = comparedWithNull(test);
            if (!(variable instanceof NameExpr name)) {
                continue;
            }
            Node declared = LocalTypes.findDeclaration(name).orElse(null);
            if (local(declared) && !mentions(present.value(), declared) && forwarded(call, declared)) {
                violations.add(violation(sourceFile, call, "Вызов '" + call.getNameAsString()
                        + "' получает '" + name + "' только при null. При наличии значения другая ветвь"
                        + " его игнорирует. Проверьте направление условия"));
            }
        }
        return violations;
    }

    public record Outcome(Expression target, Expression value) {
        public boolean sameTarget(Outcome other) {
            if (target == null || other.target() == null) {
                return target == other.target();
            }
            Node declaration = LocalTypes.findDeclaration(target).orElse(null);
            return declaration != null && declaration == LocalTypes.findDeclaration(other.target()).orElse(null);
        }
    }

    public Outcome outcome(Statement statement) {
        if (statement.isBlockStmt() && statement.asBlockStmt().getStatements().size() == 1) {
            statement = statement.asBlockStmt().getStatement(0);
        }
        if (statement instanceof ReturnStmt result && result.getExpression().isPresent()) {
            return new Outcome(null, Nodes.unwrap(result.getExpression().get()));
        }
        if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return new Outcome(assignment.getTarget(), Nodes.unwrap(assignment.getValue()));
        }
        return null;
    }

    public Expression comparedWithNull(BinaryExpr test) {
        if (Nodes.unwrap(test.getRight()).isNullLiteralExpr()) {
            return Nodes.unwrap(test.getLeft());
        }
        return Nodes.unwrap(test.getLeft()).isNullLiteralExpr() ? Nodes.unwrap(test.getRight()) : null;
    }

    public boolean local(Node declared) {
        return declared instanceof Parameter || declared instanceof VariableDeclarator variable
                && !(variable.getParentNode().orElse(null) instanceof FieldDeclaration);
    }

    public boolean mentions(Expression value, Node declared) {
        return value.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(name).orElse(null) == declared).isPresent();
    }

    // Подтверждаем, что локальный помощник действительно передаёт параметр дальше,
    // не обрабатывая отсутствие значения. Логирование и явная обработка null не подходят.
    public boolean forwarded(MethodCallExpr call, Node declared) {
        if (call.getArguments().size() != 1 || LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) != declared) {
            return false;
        }
        TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null) {
            return false;
        }
        MethodDeclaration method = MethodCalls.findCallee(call, owner).orElse(null);
        if (method == null || method.getParameters().size() != 1 || method.getBody().isEmpty()) {
            return false;
        }
        Parameter parameter = method.getParameter(0);
        if (parameter.isVarArgs() || parameter.getAnnotations().stream()
                .anyMatch(annotation -> NULLABLE.contains(annotation.getName().getIdentifier()))) {
            return false;
        }
        if (requireNonNull(parameter)) {
            return true;
        }
        for (Statement statement : method.getBody().get().getStatements()) {
            if (statement.isForEachStmt()) {
                return passesArgument(statement.asForEachStmt().getIterable(), parameter);
            }
            if (statement instanceof ReturnStmt result) {
                return result.getExpression().filter(value -> needsValue(value, parameter)).isPresent();
            }
            if (statement.isExpressionStmt() && needsValue(statement.asExpressionStmt().getExpression(), parameter)) {
                return true;
            }
            if (!statement.isExpressionStmt() || statement.findFirst(AssignExpr.class).isPresent()) {
                return false;
            }
        }
        return false;
    }

    private boolean needsValue(Expression expression, Parameter parameter) {
        Expression receiver = Nodes.unwrap(expression);
        while (receiver instanceof MethodCallExpr call) {
            if (call.getNameAsString().equals("requireNonNull") && !call.getArguments().isEmpty()
                    && call.getArguments().size() <= 2
                    && LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) == parameter
                    && JavaApiTypes.staticOwner(call, "java.util.Objects")) {
                return true;
            }
            if (call.getScope().isEmpty()) {
                return false;
            }
            receiver = Nodes.unwrap(call.getScope().get());
            if (STRING_TRANSFORMS.contains(call.getNameAsString())
                    && LocalTypes.findDeclaration(receiver).orElse(null) == parameter
                    && LibraryTypes.isType(parameter.getType(), "java.lang.String")) {
                return true;
            }
        }
        return false;
    }

    public boolean requireNonNull(Parameter parameter) {
        return parameter.getAnnotations().stream().anyMatch(annotation -> annotation.isMarkerAnnotationExpr()
                && NON_NULL.contains(annotation.getName().getIdentifier()));
    }

    public boolean passesArgument(Expression value, Parameter parameter) {
        return Nodes.unwrap(value) instanceof MethodCallExpr next && next.getArguments().size() == 1
                && !NULL_SAFE.contains(next.getNameAsString())
                && LocalTypes.findDeclaration(next.getArgument(0)).orElse(null) == parameter;
    }
}
