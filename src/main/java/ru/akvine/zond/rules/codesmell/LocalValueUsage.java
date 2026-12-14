package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

/** Привязывает обращения к объявлениям. Два одинаковых узла AST могут относиться к разным блокам. */
public final class LocalValueUsage {
    public record Finding(SimpleName identifier, boolean unusedVariable, boolean preserveEvaluation) {}

    public record Store(Node definition, SimpleName identifier, Expression value) {
        public boolean preserveEvaluation() {
            return value != null && !value.isLiteralExpr() && !value.isNameExpr();
        }
    }

    public static final class Local {
        private final VariableDeclarator declaration;
        private final Node owner;
        private final List<Store> writes = new ArrayList<>();
        private final List<Node> reads = new ArrayList<>();
        private boolean observed;
        private boolean reassigned;

        public Local(VariableDeclarator declaration, Node owner) {
            this.declaration = declaration;
            this.owner = owner;
            declaration.getInitializer().ifPresent(value ->
                    writes.add(new Store(declaration, declaration.getName(), value)));
        }

        public void access(NameExpr name) {
            Node target = name;
            while (target.getParentNode().orElse(null) instanceof EnclosedExpr enclosed) {
                target = enclosed;
            }
            Node parent = target.getParentNode().orElse(null);
            if (parent instanceof AssignExpr assignment && assignment.getTarget() == target) {
                if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                    reads.add(name);
                }
                write(assignment, name, assignment.getValue());
            } else if (parent instanceof UnaryExpr update && ReachingDefinitions.isUpdate(update)) {
                reads.add(name);
                write(update, name, update);
            } else {
                observed = true;
                reads.add(name);
            }
        }

        public void write(Expression operation, NameExpr name, Expression value) {
            reassigned = true;
            if (operation.getParentNode().orElse(null) instanceof ExpressionStmt) {
                writes.add(new Store(operation, name.getName(), value));
            } else {
                // Значение самого присваивания может использоваться условием, return или аргументом.
                observed = true;
            }
        }

        public void collect(List<Finding> result, ReachingDefinitions reaching) {
            Set<Node> live = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Node read : reads) {
                Set<Node> definitions = reaching.definitionsAt(read).orElse(null);
                if (definitions == null) {
                    // Например, захват внешней переменной анонимным классом.
                    return;
                }
                live.addAll(definitions);
            }
            for (Store store : writes) {
                if (!live.contains(store.definition())) {
                    result.add(new Finding(store.identifier(), false, store.preserveEvaluation()));
                }
            }
        }
    }

    private final Map<Node, Map<String, Node>> scopes = new IdentityHashMap<>();
    private final Map<Node, Local> locals = new IdentityHashMap<>();
    private final Set<String> names = new HashSet<>();

    public static List<Finding> analyze(SourceFile source, Predicate<VariableDeclarator> candidate) {
        LocalValueUsage index = new LocalValueUsage();
        for (VariableDeclarator variable : source.nodesOf(VariableDeclarator.class)) {
            if (candidate.test(variable)) {
                Node owner = owner(variable);
                if (owner != null && !ConstantValues.isUnreachable(variable, owner)) {
                    index.locals.put(variable, new Local(variable, owner));
                    index.names.add(variable.getNameAsString());
                }
            }
        }
        if (index.locals.isEmpty()) {
            return List.of();
        }
        index.indexScopes(source);
        for (NameExpr name : source.nodesOf(NameExpr.class)) {
            Local local = index.resolve(name, name.getNameAsString());
            if (local != null && reachable(name, local.owner)) {
                local.access(name);
            }
        }
        // JavaParser может представлять объект в value::equals узлом типа.
        for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
            if (reference.getScope().isTypeExpr()) {
                String name = LocalTypes.typeName(reference.getScope().asTypeExpr().getType());
                Local local = index.resolve(reference, name);
                if (local != null && reachable(reference, local.owner)) {
                    local.reads.add(reference);
                    local.observed = true;
                }
            }
        }
        return index.findings();
    }

    public List<Finding> findings() {
        List<Finding> findings = new ArrayList<>();
        Map<Node, List<Local>> byOwner = new IdentityHashMap<>();
        for (Local local : locals.values()) {
            if (!local.observed) {
                boolean preserve = local.writes.stream().anyMatch(Store::preserveEvaluation);
                findings.add(new Finding(local.declaration.getName(), true, preserve));
            } else if (local.reassigned && !local.writes.isEmpty()) {
                byOwner.computeIfAbsent(local.owner, key -> new ArrayList<>()).add(local);
            }
        }
        // Состояния достижимости нужны только для перезаписываемых переменных одного метода.
        byOwner.forEach((owner, candidates) -> {
            Set<String> tracked = new HashSet<>();
            candidates.forEach(local -> tracked.add(local.declaration.getNameAsString()));
            ReachingDefinitions reaching = ReachingDefinitions.forLocalWrites(owner, tracked);
            candidates.forEach(local -> local.collect(findings, reaching));
        });
        findings.sort(Comparator.comparingInt((Finding finding) ->
                        finding.identifier().getBegin().map(position -> position.line).orElse(0))
                .thenComparingInt(finding -> finding.identifier().getBegin().map(position -> position.column).orElse(0)));
        return findings;
    }

    public void indexScopes(SourceFile source) {
        for (VariableDeclarator variable : source.nodesOf(VariableDeclarator.class)) {
            if (!names.contains(variable.getNameAsString())) {
                continue;
            }
            Node scope = variable.getParentNode().flatMap(Node::getParentNode).orElse(null);
            if (scope instanceof ExpressionStmt) {
                scope = scope.getParentNode().orElse(null);
            }
            if (scope instanceof SwitchEntry entry && entry.getType() == SwitchEntry.Type.STATEMENT_GROUP) {
                scope = entry.getParentNode().orElse(null);
            }
            if (scope != null) {
                scopes.computeIfAbsent(scope, key -> new HashMap<>()).put(variable.getNameAsString(), variable);
            }
        }
        for (Parameter parameter : source.nodesOf(Parameter.class)) {
            if (names.contains(parameter.getNameAsString())) {
                parameter.getParentNode().ifPresent(scope ->
                        scopes.computeIfAbsent(scope, key -> new HashMap<>()).put(parameter.getNameAsString(), parameter));
            }
        }
    }

    public Local resolve(Node usage, String name) {
        if (!names.contains(name)) {
            return null;
        }
        for (Node scope = usage; scope != null; scope = scope.getParentNode().orElse(null)) {
            Map<String, Node> symbols = scopes.get(scope);
            Node declaration = symbols == null ? null : symbols.get(name);
            if (declaration == null) {
                continue;
            }
            if (declaration instanceof Parameter || declaration.getParentNode().orElse(null) instanceof FieldDeclaration
                    || declaration.getBegin().isEmpty() || usage.getBegin().isEmpty()
                    || !declaration.getBegin().orElseThrow().isAfter(usage.getBegin().orElseThrow())) {
                return locals.get(declaration);
            }
        }
        return null;
    }

    public static Node owner(Node declaration) {
        Node lambda = null;
        for (Node node = declaration; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof CallableDeclaration<?> || node instanceof InitializerDeclaration
                    || node instanceof CompactConstructorDeclaration) {
                return node;
            }
            if (node instanceof LambdaExpr) {
                lambda = node;
            }
        }
        return lambda;
    }

    public static boolean reachable(Node usage, Node owner) {
        if (ConstantValues.isUnreachable(usage, owner)) {
            return false;
        }
        Node child = usage;
        while (child != null && child != owner) {
            Node parent = child.getParentNode().orElse(null);
            if (parent instanceof BinaryExpr test && test.getRight() == child) {
                boolean and = test.getOperator() == BinaryExpr.Operator.AND;
                if ((and || test.getOperator() == BinaryExpr.Operator.OR)
                        && ConstantValues.condition(test.getLeft()).filter(value -> value != and).isPresent()) {
                    return false;
                }
            }
            child = parent;
        }
        return true;
    }
}
