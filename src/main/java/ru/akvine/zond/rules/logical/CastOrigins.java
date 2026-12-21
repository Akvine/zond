package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

public final class CastOrigins {
    private static final Set<String> ELEMENT_OPERATIONS = Set.of("map", "mapToInt", "mapToLong", "mapToDouble",
            "flatMap", "peek", "filter", "forEach", "forEachOrdered", "anyMatch", "allMatch", "noneMatch");
    private static final Set<String> PRESERVING = Set.of("distinct", "sorted", "limit", "skip", "sequential",
            "parallel", "unordered", "peek", "filter", "takeWhile", "dropWhile");

    private CastOrigins() {
    }

    public static boolean checkedElements(CastExpr cast) {
        Node source = LocalTypes.findDeclaration(Nodes.unwrap(cast.getExpression())).orElse(null);
        if (source == null || ConstantValues.isReassigned(source)) {
            return false;
        }
        if (source instanceof VariableDeclarator variable) {
            return enumConstant(variable, cast.getType());
        }
        if (!(source instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda)
                || lambda.getParameters().size() != 1
                || !(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !ELEMENT_OPERATIONS.contains(call.getNameAsString())) {
            return false;
        }
        boolean filtered = false;
        Expression cursor = call.getScope().orElse(null);
        while (cursor instanceof MethodCallExpr stage) {
            String name = stage.getNameAsString();
            if ((name.equals("stream") || name.equals("parallelStream")) && stage.getArguments().isEmpty()) {
                return filtered;
            }
            if (!PRESERVING.contains(name)) {
                return false;
            }
            if ((name.equals("filter") || name.equals("takeWhile")) && stage.getArguments().size() == 1
                    && restricts(stage.getArgument(0), cast.getType())) {
                filtered = true;
            }
            cursor = stage.getScope().orElse(null);
        }
        return false;
    }

    private static boolean restricts(Expression predicate, Type target) {
        if (predicate instanceof MethodReferenceExpr reference) {
            return reference.getIdentifier().equals("isInstance") && reference.getScope() instanceof ClassExpr literal
                    && CastChecks.matches(literal.getType(), target);
        }
        if (!(predicate instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || lambda.getExpressionBody().isEmpty()) {
            return false;
        }
        Parameter value = lambda.getParameter(0);
        return Guards.implies(lambda.getExpressionBody().get(), true, (test, truth) ->
                test.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(name).orElse(null) == value)
                        .filter(name -> CastChecks.proves(test, truth, name, target)).isPresent());
    }

    private static boolean enumConstant(VariableDeclarator variable, Type target) {
        ForEachStmt loop = variable.findAncestor(ForEachStmt.class).orElse(null);
        if (!LocalTypes.typeName(target).equals("Enum") || loop == null
                || loop.getVariable().getVariable(0) != variable) {
            return false;
        }
        Expression source = loop.getIterable();
        if (source instanceof NameExpr name) {
            VariableDeclarator array = LocalTypes.stableLocal(name).orElse(null);
            if (array == null || array.getInitializer().isEmpty() || Nodes.enclosingCallable(loop).stream().anyMatch(body ->
                    body.findFirst(NameExpr.class, occurrence -> occurrence != name
                            && occurrence.getBegin().flatMap(begin -> loop.getEnd().map(begin::isBefore)).orElse(true)
                            && LocalTypes.findDeclaration(occurrence).orElse(null) == array
                            && !readOnly(occurrence)).isPresent())) {
                return false;
            }
            source = array.getInitializer().get();
        }
        return source instanceof MethodCallExpr call && call.getNameAsString().equals("getEnumConstants")
                && call.getArguments().isEmpty()
                && call.getScope().flatMap(LocalTypes::typeOf).filter("Class"::equals).isPresent();
    }

    private static boolean readOnly(NameExpr name) {
        if (name.getParentNode().orElse(null) instanceof ArrayAccessExpr access && access.getName() == name) {
            return !(access.getParentNode().orElse(null) instanceof AssignExpr assignment && assignment.getTarget() == access);
        }
        return name.getParentNode().orElse(null) instanceof FieldAccessExpr field
                && field.getScope() == name && field.getNameAsString().equals("length");
    }
}
