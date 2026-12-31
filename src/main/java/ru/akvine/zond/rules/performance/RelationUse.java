package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ConstructorSelection;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Отдельно проверяет получение ссылки и первое обращение, для которого потребуются данные прокси. */
public final class RelationUse {
    private static final Set<String> CHECKS = Set.of("isNull", "nonNull", "requireNonNull", "isInitialized",
            "isLoaded", "getIdentifier", "isPropertyInitialized");
    private static final Set<String> PRESERVING = Set.of("limit", "skip", "parallel", "sequential", "unordered", "onClose");
    private static final int DEPTH = 6;
    private final Map<Node, Map<String, Boolean[]>> reads = new IdentityHashMap<>();
    private final CallGraph graph;
    private final ProjectClasses classes;
    private final ProxyAccess proxy;
    private final int targetJava;

    public RelationUse(CallGraph graph, ProjectClasses classes, SpringConditions settings, int targetJava) {
        this.classes = classes;
        this.proxy = new ProxyAccess(classes, settings);
        this.graph = graph;
        this.targetJava = targetJava;
    }

    public static boolean active(Expression site) {
        return !ConstantValues.isUnreachable(site, null) && !LazyPipeline.insideDormantCallback(site)
                && !CodeContexts.isDeferred(site);
    }

    public boolean loaded(MethodCallExpr getter, String entity) {
        return active(getter) && !guarded(getter, getter) && dereferenced(getter, DEPTH, entity);
    }

    public boolean dereferenced(Expression expression, int budget, String entity) {
        if (budget <= 0) {
            return false;
        }
        Expression current = expression;
        Node parent = current.getParentNode().orElse(null);
        while (parent instanceof Expression wrapper && (wrapper.isEnclosedExpr() || wrapper.isCastExpr())) {
            current = wrapper;
            parent = current.getParentNode().orElse(null);
        }
        if (parent instanceof VariableDeclarator local && local.getInitializer().orElse(null) == current
                && !ConstantValues.isReassigned(local)) {
            return Nodes.localBindingScope(local).filter(scope -> uses(scope, local, local.getNameAsString(), budget - 1, entity))
                    .isPresent();
        }
        if (parent instanceof MethodCallExpr call) {
            if (call.getScope().orElse(null) == current) {
                if (proxy.safe(entity, call.getNameAsString())
                        && (call.getArguments().isEmpty() || call.getNameAsString().equals("equals"))) {
                    return false;
                }
                return !Evidence.named(call, "stream", "parallelStream") || !LazyPipeline.unconsumed(call, true, 24);
            }
            if (call.getNameAsString().equals("identityHashCode") && LibrarySymbols.on(call, "java.lang.System")
                    || call.getNameAsString().equals("equals") && LibrarySymbols.on(call, "java.util.Objects")
                    && proxy.safe(entity, "equals")) {
                return false;
            }
            if (CHECKS.contains(call.getNameAsString()) && graph.targetsOf(call).isEmpty()) {
                return call.getNameAsString().equals("requireNonNull") && dereferenced(call, budget - 1, entity);
            }
            return passed(call, current, budget, entity);
        }
        if (parent instanceof ObjectCreationExpr creation) {
            ConstructorDeclaration target = classes.resolve(creation.getType())
                    .flatMap(type -> ConstructorSelection.choose(type.getConstructors(), creation.getArguments())).orElse(null);
            if (target == null) {
                return true;
            }
            for (int i = 0; i < Math.min(creation.getArguments().size(), target.getParameters().size()); i++) {
                if (creation.getArgument(i) == current) {
                    Parameter parameter = target.getParameter(i);
                    return uses(target.getBody(), parameter, parameter.getNameAsString(), budget - 1, entity);
                }
            }
            return true;
        }
        LambdaExpr mapping = enclosingResult(current);
        if (mapping != null && mapping.getParentNode().orElse(null) instanceof MethodCallExpr operation) {
            return pipeline(operation, budget - 1, entity);
        }
        return parent instanceof ForEachStmt loop && loop.getIterable() == current;
    }

    public boolean uses(Node scope, Node binding, String name, int budget, String entity) {
        if (budget <= 0) {
            return false;
        }
        Boolean[] cached = reads.computeIfAbsent(binding, ignored -> new HashMap<>())
                .computeIfAbsent(entity, ignored -> new Boolean[DEPTH + 1]);
        if (cached[budget] != null) {
            return cached[budget];
        }
        boolean found = scope.findFirst(NameExpr.class, reference -> reference.getNameAsString().equals(name)
                && LocalTypes.findDeclaration(reference).orElse(null) == binding
                && active(reference) && !(binding instanceof VariableDeclarator
                && LocalTypes.initialExpression(reference) instanceof MethodCallExpr getter && guarded(reference, getter))
                && dereferenced(reference, budget, entity)).isPresent();
        cached[budget] = found;
        return found;
    }

    public boolean passed(MethodCallExpr call, Expression argument, int budget, String entity) {
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.isEmpty() || targets.size() > 4) {
            return true;
        }
        for (MethodDeclaration target : targets) {
            for (int i = 0; i < Math.min(call.getArguments().size(), target.getParameters().size()); i++) {
                if (call.getArgument(i) != argument) {
                    continue;
                }
                Parameter parameter = target.getParameter(i);
                if (target.getBody().isEmpty() || uses(target.getBody().get(), parameter,
                        parameter.getNameAsString(), budget - 1, entity)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static LambdaExpr enclosingResult(Expression result) {
        Node node = result.getParentNode().orElse(null);
        if (node instanceof ReturnStmt || node instanceof ExpressionStmt) {
            for (; node != null && !(node instanceof CallableDeclaration<?>); node = node.getParentNode().orElse(null)) {
                if (node instanceof LambdaExpr lambda) {
                    return lambda;
                }
            }
        }
        return null;
    }

    public boolean pipeline(MethodCallExpr operation, int budget, String entity) {
        if (budget <= 0 || !operation.getNameAsString().equals("map") || LazyPipeline.dormant(operation)) {
            return false;
        }
        MethodCallExpr stage = StreamDemand.nextCall(operation);
        for (int step = 0; stage != null && step < 16; step++, stage = StreamDemand.nextCall(stage)) {
            if (PRESERVING.contains(stage.getNameAsString())) {
                continue;
            }
            if (stage.getArguments().size() != 1 || StreamDemand.at(stage, targetJava).skipped()) {
                return false;
            }
            Expression fn = stage.getArgument(0);
            if (fn instanceof MethodReferenceExpr reference) {
                if (stage.getNameAsString().equals("filter") && reference.getIdentifier().equals("nonNull")) {
                    continue;
                }
                List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
                if (targets.size() == 1 && targets.getFirst().getParameters().size() == 1
                        && targets.getFirst().getBody().isPresent()) {
                    MethodDeclaration method = targets.getFirst();
                    Parameter parameter = method.getParameter(0);
                    return uses(method.getBody().get(), parameter, parameter.getNameAsString(), budget - 1, entity);
                }
                return !proxy.safe(entity, reference.getIdentifier()) && !CHECKS.contains(reference.getIdentifier());
            }
            if (!(fn instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
                return false;
            }
            Parameter param = lambda.getParameter(0);
            if (uses(lambda.getBody(), param, param.getNameAsString(), budget - 1, entity)) {
                return true;
            }
            if (!Evidence.named(stage, "filter", "peek", "takeWhile", "dropWhile")) {
                return false;
            }
        }
        return false;
    }

    public static String prerequisite(Expression site) {
        Node child = site;
        for (Node node = site.getParentNode().orElse(null); node != null && !(node instanceof CallableDeclaration<?>)
                && !Nodes.isLoop(node); child = node, node = node.getParentNode().orElse(null)) {
            if (!(node instanceof IfStmt branch) || branch.getThenStmt() != child
                    || !(Nodes.unwrap(branch.getCondition()) instanceof MethodCallExpr check)
                    || !check.getNameAsString().equals("isInitialized") || check.getArguments().size() != 1
                    || !LibrarySymbols.on(check, "org.hibernate.Hibernate")) {
                continue;
            }
            Expression value = LocalTypes.initialExpression(check.getArgument(0));
            if (value instanceof MethodCallExpr read && read.getArguments().isEmpty()
                    && site instanceof MethodCallExpr getter && getter.getScope().isPresent()
                    && read.getScope().isPresent()) {
                Node binding = LocalTypes.aliasRoot(read.getScope().get()).orElse(null);
                if (binding != null && binding == LocalTypes.aliasRoot(getter.getScope().get()).orElse(null)) {
                    return RelationPaths.property(read.getNameAsString());
                }
            }
        }
        return null;
    }

    public static boolean guarded(Node access, MethodCallExpr getter) {
        Node child = access;
        for (Node node = child.getParentNode().orElse(null); node != null && !(node instanceof CallableDeclaration<?>);
             child = node, node = node.getParentNode().orElse(null)) {
            if (node instanceof IfStmt branch && child != branch.getCondition()
                    && initialized(branch.getCondition(), getter, branch.getThenStmt() == child)) {
                return true;
            }
            if (node instanceof ConditionalExpr choice && child != choice.getCondition()
                    && initialized(choice.getCondition(), getter, child == choice.getThenExpr())) {
                return true;
            }
            if (node instanceof BinaryExpr binary && child == binary.getRight()
                    && (binary.getOperator() == BinaryExpr.Operator.AND && initialized(binary.getLeft(), getter, true)
                    || binary.getOperator() == BinaryExpr.Operator.OR && initialized(binary.getLeft(), getter, false))) {
                return true;
            }
            if (node instanceof BlockStmt block && child instanceof Statement current) {
                for (Statement earlier : block.getStatements()) {
                    if (earlier == current) {
                        break;
                    }
                    if (earlier instanceof IfStmt branch && branch.getElseStmt().isEmpty()
                            && Loops.skipsRest(branch.getThenStmt()) && initialized(branch.getCondition(), getter, false)) {
                        return true;
                    }
                }
            }
            if (Nodes.isLoop(node)) {
                break;
            }
        }
        return false;
    }

    public static boolean initialized(Expression condition, MethodCallExpr getter, boolean expected) {
        Expression test = Nodes.unwrap(condition);
        if (test instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return initialized(unary.getExpression(), getter, !expected);
        }
        if (expected && test instanceof BinaryExpr both && both.getOperator() == BinaryExpr.Operator.AND) {
            return initialized(both.getLeft(), getter, true) || initialized(both.getRight(), getter, true);
        }
        if (!expected || !(test instanceof MethodCallExpr call)) {
            return false;
        }
        boolean hibernate = call.getNameAsString().equals("isInitialized") && LibrarySymbols.on(call, "org.hibernate.Hibernate");
        boolean jpa = call.getNameAsString().equals("isLoaded") && call.getScope().filter(scope ->
                LocalTypes.typeOf(scope).filter(Set.of("PersistenceUnitUtil", "PersistenceUtil")::contains).isPresent()
                        || scope instanceof MethodCallExpr util && Evidence.named(util, "getPersistenceUnitUtil", "getPersistenceUtil"))
                .isPresent();
        if (jpa && call.getArguments().size() == 2 && call.getArgument(1).isStringLiteralExpr()) {
            Node binding = getter.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
            return binding != null && binding == LocalTypes.aliasRoot(call.getArgument(0)).orElse(null)
                    && call.getArgument(1).asStringLiteralExpr().asString().equals(RelationPaths.property(getter.getNameAsString()));
        }
        if (!(hibernate || jpa) || call.getArguments().size() != 1) {
            return false;
        }
        Expression checked = LocalTypes.initialExpression(call.getArgument(0));
        return checked instanceof MethodCallExpr previous && sameGetter(previous, getter);
    }

    public static boolean sameGetter(MethodCallExpr left, MethodCallExpr right) {
        if (!left.getNameAsString().equals(right.getNameAsString()) || !left.getArguments().isEmpty()
                || left.getScope().isEmpty() || right.getScope().isEmpty()) {
            return false;
        }
        Node binding = LocalTypes.aliasRoot(left.getScope().get()).orElse(null);
        return binding != null && binding == LocalTypes.aliasRoot(right.getScope().get()).orElse(null);
    }
}
