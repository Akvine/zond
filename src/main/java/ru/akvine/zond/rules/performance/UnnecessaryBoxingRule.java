package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
public class UnnecessaryBoxingRule extends AbstractRule {
    public record Conversion(String primitive, String parser, boolean radix) {
    }

    private static final Map<String, Conversion> PARSERS = Map.of(
            "Boolean", new Conversion("boolean", "parseBoolean", false),
            "Byte", new Conversion("byte", "parseByte", true),
            "Short", new Conversion("short", "parseShort", true),
            "Integer", new Conversion("int", "parseInt", true),
            "Long", new Conversion("long", "parseLong", true),
            "Float", new Conversion("float", "parseFloat", false),
            "Double", new Conversion("double", "parseDouble", false));

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("valueOf") || call.getScope().isEmpty()
                    || call.getArguments().isEmpty()) {
                continue;
            }
            String wrapper = MethodCalls.receiverName(call.getScope().get());
            Conversion conversion = PARSERS.get(wrapper);
            if (conversion == null || !unboxed(call, conversion.primitive())
                    || !MethodCalls.isStaticCallOn(call, "java.lang." + wrapper)
                    || !stringOverload(call, conversion)) {
                continue;
            }
            violations.add(violation(sourceFile, call, wrapper + ".valueOf возвращает объект, который сразу"
                    + " распаковывается в " + conversion.primitive() + ". Для разбора строки используйте "
                    + wrapper + "." + conversion.parser() + " с теми же аргументами"));
        }
        return violations;
    }

    public boolean stringOverload(MethodCallExpr call, Conversion conversion) {
        int count = call.getArguments().size();
        if (count != 1 && !(count == 2 && conversion.radix())) {
            return false;
        }
        Expression first = Nodes.unwrap(call.getArgument(0));
        return LibraryTypes.isType(first, "java.lang.String")
                || first instanceof MethodCallExpr property && property.getNameAsString().equals("getProperty")
                && MethodCalls.isStaticCallOn(property, "java.lang.System");
    }

    public boolean unboxed(MethodCallExpr call, String primitive) {
        Expression value = call;
        while (value.getParentNode().orElse(null) instanceof EnclosedExpr parentheses) {
            value = parentheses;
        }
        Node parent = value.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator variable) {
            return variable.getType().isPrimitiveType() && primitive.equals(variable.getType().asString());
        }
        if (parent instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return LocalTypes.typeOf(assignment.getTarget()).filter(primitive::equals).isPresent();
        }
        if (parent instanceof ReturnStmt result) {
            return Nodes.enclosingCallable(result).filter(node -> node instanceof MethodDeclaration method
                    && method.getType().isPrimitiveType() && primitive.equals(method.getType().asString())
                    && !Nodes.isInNestedScope(result, method)).isPresent();
        }
        if (parent instanceof MethodCallExpr next) {
            return next.getScope().orElse(null) == value && next.getArguments().isEmpty()
                    && next.getNameAsString().equals(primitive + "Value");
        }
        return primitive.equals("boolean") && condition(parent, value);
    }

    public boolean condition(Node parent, Expression value) {
        return parent instanceof IfStmt branch && branch.getCondition() == value
                || parent instanceof WhileStmt loop && loop.getCondition() == value
                || parent instanceof DoStmt repeat && repeat.getCondition() == value
                || parent instanceof ForStmt counter && counter.getCompare().orElse(null) == value
                || parent instanceof ConditionalExpr ternary && ternary.getCondition() == value
                || parent instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT
                || parent instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.AND
                || binary.getOperator() == BinaryExpr.Operator.OR);
    }

    @Override
    public String code() {
        return RuleCodes.UNNECESSARY_BOXING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет разбор строки через valueOf с немедленной распаковкой в примитив";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
