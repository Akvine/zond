package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.javaapi.JdkExpressions;
import ru.akvine.zond.rules.support.javaapi.JdkType;

import java.util.List;
import java.util.stream.Stream;

/** В reduce первое значение — накопитель. Простого наличия оператора «+» недостаточно. */
public final class StringReduction {
    private static final String STRING = "java.lang.String";

    private StringReduction() {
    }

    public static boolean copies(MethodCallExpr reduction, DataTraversal traversal, ProjectClasses classes) {
        int count = reduction.getArguments().size();
        int slot = count == 1 ? 0 : reduction.getNameAsString().equals("reducing") ? count - 1 : 1;
        Expression reducer = LocalTypes.initialExpression(reduction.getArgument(slot));
        if (reducer instanceof MethodReferenceExpr reference) {
            if (reference.getIdentifier().equals("concat") && reference.getScope().isTypeExpr()
                    && LibraryTypes.compatible(reference.getScope().asTypeExpr().getType(), STRING)) {
                return true;
            }
            List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
            return targets.size() == 1 && merges(targets.getFirst(), 0);
        }
        if (!(reducer instanceof LambdaExpr lambda) || lambda.getParameters().size() != 2) {
            return false;
        }
        Expression result = lambda.getExpressionBody().orElseGet(() -> lambda.getBody() instanceof BlockStmt block
                ? returned(block) : null);
        if (result == null) {
            return false;
        }
        Parameter accumulator = lambda.getParameter(0);
        boolean string = LibraryTypes.compatible(accumulator.getType(), STRING)
                || count > 1 && StringGrowth.text(reduction.getArgument(0))
                || stringElements(traversal.input());
        if (StringGrowth.copies(result, accumulator, string)) {
            return true;
        }
        if (!(result instanceof MethodCallExpr call) || call.getArguments().size() != 2
                || call.getScope().isPresent() && !call.getScope().orElseThrow().isThisExpr()) {
            return false;
        }
        TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null) {
            return false;
        }
        MethodDeclaration helper = MethodCalls.findCallee(call, owner).orElse(null);
        for (int i = 0; i < 2; i++) {
            if (LocalTypes.aliasRoot(call.getArgument(i)).orElse(null) == accumulator) {
                return helper != null && merges(helper, i);
            }
        }
        return false;
    }

    public static boolean merges(MethodDeclaration method, int index) {
        if (method.getParameters().size() != 2 || method.getBody().isEmpty()
                || !LibraryTypes.compatible(method.getType(), STRING)
                || !LibraryTypes.compatible(method.getParameter(index).getType(), STRING)) {
            return false;
        }
        Expression result = returned(method.getBody().orElseThrow());
        return result != null && StringGrowth.copies(result, method.getParameter(index), true);
    }

    public static Expression returned(BlockStmt block) {
        if (block.getStatements().size() == 1 && block.getStatement(0) instanceof ReturnStmt result) {
            return result.getExpression().map(Nodes::unwrap).orElse(null);
        }
        return null;
    }

    public static boolean stringElements(Expression input) {
        if (input instanceof MethodCallExpr call && call.getNameAsString().equals("stream")
                && call.getArguments().size() == 1 && LibrarySymbols.on(call, "java.util.Arrays")) {
            Expression array = LocalTypes.initialExpression(call.getArgument(0));
            if (array instanceof MethodCallExpr conversion && conversion.getNameAsString().equals("toArray")
                    && conversion.getArguments().size() == 1
                    && conversion.getArgument(0) instanceof MethodReferenceExpr factory && factory.getScope().isTypeExpr()) {
                Type type = factory.getScope().asTypeExpr().getType();
                return type.isArrayType() && LibraryTypes.compatible(type.asArrayType().getComponentType(), STRING);
            }
        }
        return input.findCompilationUnit().map(unit -> {
            JdkType type = new JdkExpressions(unit, (site, selection) -> {}).value(input);
            return type != null && type.raw() == Stream.class && type.arguments().size() == 1
                    && type.arguments().getFirst().raw() == String.class;
        }).orElse(false);
    }
}
