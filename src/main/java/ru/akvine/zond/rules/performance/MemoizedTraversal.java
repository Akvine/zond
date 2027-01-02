package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.CollectionProperty;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationMemo;
import ru.akvine.zond.rules.support.KeyCardinality;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LombokAccessors;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

/** Отдельный порог для стоимости. Две загрузки по двум размерам пачек всё ещё важны для правил корректности. */
public final class MemoizedTraversal {
    private static final Set<String> READS = Set.of("computeIfAbsent", "get", "getOrDefault", "containsKey",
            "containsValue", "isEmpty", "size");

    private MemoizedTraversal() {
    }

    public static boolean bounded(Expression function, MethodCallExpr call) {
        if (!call.getNameAsString().equals("computeIfAbsent") || !(function instanceof LambdaExpr lambda)
                || call.getArguments().size() != 2 || call.getArgument(1) != lambda || call.getScope().isEmpty()) {
            return false;
        }
        Node loop = Loops.enclosingIteration(call).orElse(null);
        if (loop == null || Loops.isRepeated(loop) || call.findAncestor(TryStmt.class)
                .filter(attempt -> Nodes.isInside(attempt, loop)).isPresent()
                || !BatchKey.bounded(call.getArgument(0), loop, 0)
                && !IterationBounds.isSmallBound(KeyCardinality.maximum(call.getArgument(0), loop))
                || !IterationMemo.retainsValue(call, loop) && !privateCache(call)) {
            return false;
        }
        Expression result = IterationMemo.result(lambda);
        return result != null && stored(result, 0);
    }

    public static boolean privateCache(MethodCallExpr call) {
        Node variable = call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        if (!(variable instanceof VariableDeclarator map)
                || !(map.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !field.isPrivate() || !field.isFinal()
                || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || !(map.getInitializer().orElse(null) instanceof ObjectCreationExpr created)
                || created.getAnonymousClassBody().isPresent()
                || !LibraryTypes.compatible(created.getType(), "java.util.concurrent.ConcurrentHashMap")) {
            return false;
        }
        String name = map.getNameAsString();
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        if (LombokAccessors.of(owner).readField(getter).isPresent()
                || LombokAccessors.of(owner).readField(name).isPresent()) {
            return false;
        }
        for (NameExpr use : owner.findAll(NameExpr.class)) {
            if (use.getNameAsString().equals(map.getNameAsString())
                    && LocalTypes.findDeclaration(use).orElse(null) == map && !preserves(use)) {
                return false;
            }
        }
        for (FieldAccessExpr use : owner.findAll(FieldAccessExpr.class)) {
            if (use.getNameAsString().equals(map.getNameAsString()) && !preserves(use)) {
                return false;
            }
        }
        return true;
    }

    public static boolean preserves(Expression use) {
        return use.getParentNode().orElse(null) instanceof MethodCallExpr call && call.getScope().orElse(null) == use
                && READS.contains(call.getNameAsString());
    }

    public static boolean stored(Expression input, int depth) {
        if (depth >= 4) {
            return false;
        }
        Expression result = LocalTypes.initialExpression(input);
        if (IterationUse.nonNull(result)) {
            return true;
        }
        if (!(result instanceof MethodCallExpr call)) {
            return false;
        }
        if (textValue(call)) {
            return true;
        }
        MethodDeclaration method = Types.declaration(call).orElseGet(() -> localTarget(call));
        if (method == null) {
            return false;
        }
        List<Expression> returns = InvocationFrame.returns(method);
        return !returns.isEmpty() && returns.stream().allMatch(value -> stored(value, depth + 1));
    }

    public static boolean textValue(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return call.getNameAsString().equals("toString") && call.getScope().filter(receiver ->
                    LibraryTypes.matches(receiver, Set.of("StringBuilder", "StringBuffer", "String"))).isPresent();
        }
        if (call.getArguments().size() != 1) {
            return false;
        }
        if (call.getNameAsString().equals("valueOf") && LibrarySymbols.on(call, "java.lang.String")) {
            return LocalTypes.typeOf(call.getArgument(0))
                    .filter(Set.of("int", "long", "double", "boolean")::contains).isPresent();
        }
        return call.getNameAsString().equals("toString")
                && (LibrarySymbols.on(call, "java.lang.Integer") || LibrarySymbols.on(call, "java.lang.Long"));
    }

    public static MethodDeclaration localTarget(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        TypeDeclaration<?> owner = receiver == null || receiver.isThisExpr()
                ? call.findAncestor(TypeDeclaration.class).orElse(null)
                : LocalTypes.aliasRoot(receiver).map(CollectionProperty::ownerType).orElse(null);
        return owner == null ? null : MethodCalls.findCallee(call, owner).orElse(null);
    }
}
