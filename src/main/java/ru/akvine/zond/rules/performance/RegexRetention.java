package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamDemand;

/** Предварительная компиляция отдельных шаблонов при загрузке правил, если результат сохраняется. */
public final class RegexRetention {
    private RegexRetention() {
    }

    public static boolean stores(Expression compilation, RepeatedExecutions.Origin origin) {
        Node parent = compilation.getParentNode().orElse(null);
        if (parent instanceof AssignExpr assignment && origin != null && assignment.getValue() == compilation
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return retainedField(assignment);
        }
        Expression creator = compilation;
        LambdaExpr lambda = compilation.findAncestor(LambdaExpr.class).orElse(null);
        if (compilation.isMethodCallExpr() && lambda != null && lambda.getExpressionBody().orElse(null) == compilation) {
            creator = lambda;
        }
        if (!(creator.getParentNode().orElse(null) instanceof MethodCallExpr use)
                || use.getScope().isEmpty() || use.getArguments().isEmpty()) {
            return false;
        }
        if (use.getNameAsString().equals("map") && use.getArgument(0) == creator) {
            MethodCallExpr collect = StreamDemand.nextCall(use);
            return collect != null && Evidence.named(collect, "toList", "toArray", "collect")
                    && !Loops.isRepeated(collect) && retainedResult(collect);
        }
        if (!Evidence.named(use, "put", "putIfAbsent", "computeIfAbsent", "add")
                || use.getArgument(use.getArguments().size() - 1) != creator) {
            return false;
        }
        Expression storage = use.getScope().get();
        Node owner = LocalTypes.aliasRoot(storage).orElse(null);
        Node loop = Loops.enclosingIteration(use).orElse(null);
        return owner != null && loop != null && !Nodes.isInside(owner, loop)
                && (LinearSources.isMap(storage) || LinearSources.isCollection(storage));
    }

    public static boolean retainedResult(MethodCallExpr collect) {
        Node parent = collect.getParentNode().orElse(null);
        return parent instanceof VariableDeclarator || parent instanceof ReturnStmt || parent instanceof AssignExpr;
    }

    public static boolean retainedField(AssignExpr assignment) {
        if (!(LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isStatic()
                || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || !LibraryTypes.compatible(variable.getType(), "java.util.regex.Pattern")) {
            return false;
        }
        MethodDeclaration initializer = assignment.findAncestor(MethodDeclaration.class).orElse(null);
        for (MethodDeclaration method : owner.getMethods()) {
            if (method != initializer && method.findFirst(MethodCallExpr.class, call ->
                    Evidence.named(call, "matcher", "split", "splitAsStream", "asPredicate", "asMatchPredicate")
                            && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == variable).isPresent()) {
                return true;
            }
        }
        return false;
    }
}
