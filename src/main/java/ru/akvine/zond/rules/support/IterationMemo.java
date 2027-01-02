package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;

import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.support.IterationUse.NULL_DEPENDENT;
import static ru.akvine.zond.rules.support.IterationUse.ONCE;
import static ru.akvine.zond.rules.support.IterationUse.REPEATED;

/** Устойчивая пара из локальной карты и неизменяемого ключа во всех проходах цикла. */
public final class IterationMemo {
    private static final Set<String> MAPS = Set.of("HashMap", "LinkedHashMap", "TreeMap", "ConcurrentHashMap", "EnumMap");
    private static final Set<String> READS = Set.of("get", "getOrDefault", "containsKey", "containsValue", "isEmpty", "size");
    private static final Set<String> IMMUTABLE = Set.of("Byte", "Short", "Integer", "Long", "Float", "Double",
            "Boolean", "Character", "String");

    private IterationMemo() {
    }

    public static IterationUse of(Node site, Node loop) {
        Expression function = DataCallbacks.function(site);
        if (function == null || !(function.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("computeIfAbsent") || call.getArguments().size() != 2
                || call.getArgument(1) != function || call.getScope().isEmpty() || !Nodes.isInside(call, loop)) {
            return REPEATED;
        }
        if (Loops.endsIteration(call)) {
            return ONCE;
        }
        Node outer = loop;
        while (true) {
            if (outer instanceof LambdaExpr lambda && !sequential(lambda)) {
                return REPEATED;
            }
            Node next = Loops.enclosingIteration(outer).orElse(null);
            if (next == null) {
                break;
            }
            outer = next;
        }
        if (site.findAncestor(TryStmt.class)
                .filter(attempt -> Nodes.isInside(attempt, loop)).isPresent()) {
            return REPEATED;
        }
        if (!stableKey(call.getArgument(0), outer) || !retainsValue(call, outer)) {
            return REPEATED;
        }
        if (function instanceof MethodReferenceExpr reference) {
            if (reference.getScope().isThisExpr() && Nodes.enclosingCallable(reference)
                    .flatMap(Node::getParentNode).orElse(null) instanceof TypeDeclaration<?> owner) {
                List<MethodDeclaration> targets = MethodReferences.declarations(reference, owner);
                if (targets.size() == 1 && IterationUse.returnsNonNull(targets.getFirst())) {
                    return ONCE;
                }
            }
            return NULL_DEPENDENT;
        }
        Expression value = result((LambdaExpr) function);
        if (value == null || value.isNullLiteralExpr()) {
            return REPEATED;
        }
        return IterationUse.nonNull(value) ? ONCE : NULL_DEPENDENT;
    }

    public static boolean sequential(LambdaExpr lambda) {
        if (!(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return false;
        }
        if (Evidence.named(call, "forEach", "removeIf", "replaceAll")
                && LinearSources.isCollection(call.getScope().get())) {
            return true;
        }
        TraversalSource source = TraversalSource.before(call, null, 0);
        return source != null && !source.parallel();
    }

    public static boolean stableKey(Expression key, Node loop) {
        if (ConstantValues.evaluate(key).isPresent()) {
            return true;
        }
        Node variable = LocalTypes.findDeclaration(key).orElse(null);
        if (variable == null || Nodes.isInside(variable, loop) || ConstantValues.isReassigned(variable)
                || !(variable instanceof Parameter || variable instanceof VariableDeclarator v
                && v.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return false;
        }
        Type type = LibraryTypes.declarationType(variable).orElse(null);
        return type != null && (type.isPrimitiveType() || IMMUTABLE.contains(LocalTypes.typeName(type))
                && LibraryTypes.compatible(type, "java.lang." + LocalTypes.typeName(type)));
    }

    public static boolean retainsValue(MethodCallExpr call, Node loop) {
        Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
        if (!(LocalTypes.aliasRoot(scope).orElse(null) instanceof VariableDeclarator map)
                || !(map.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || Nodes.isInside(map, loop) || ConstantValues.isReassigned(map)
                || !(map.getInitializer().orElse(null) instanceof ObjectCreationExpr creation)
                || creation.getAnonymousClassBody().isPresent() || !LinearSources.libraryType(creation.getType(), MAPS)) {
            return false;
        }
        Node block = Nodes.localBindingScope(map).orElse(null);
        if (block == null) {
            return false;
        }
        for (NameExpr use : block.findAll(NameExpr.class)) {
            if (use != scope && LocalTypes.aliasRoot(use).orElse(null) == map && !preserves(use)
                    && !(afterLoop(use, loop) && !Loops.isRepeated(loop))) {
                return false;
            }
        }
        return true;
    }

    public static boolean afterLoop(NameExpr use, Node loop) {
        if (!(loop.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        return Nodes.isInside(use, block) && loop.getEnd().isPresent() && use.getBegin().isPresent()
                && loop.getEnd().get().isBefore(use.getBegin().get());
    }

    /** Проверяем и выход карты наружу до цикла, и изменения через второе имя. */
    public static boolean preserves(NameExpr use) {
        Node parent = use.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator alias) {
            return alias.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                    && !ConstantValues.isReassigned(alias);
        }
        if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != use) {
            return false;
        }
        return READS.contains(call.getNameAsString()) || Evidence.named(call, "put", "putIfAbsent")
                && call.getArguments().size() == 2 && IterationUse.nonNull(call.getArgument(1));
    }

    public static Expression result(LambdaExpr callback) {
        if (callback.getExpressionBody().isPresent()) {
            return Nodes.unwrap(callback.getExpressionBody().get());
        }
        if (callback.getBody() instanceof BlockStmt block && block.getStatements().size() == 1
                && block.getStatement(0) instanceof ReturnStmt result) {
            return result.getExpression().map(Nodes::unwrap).orElse(null);
        }
        return null;
    }
}
