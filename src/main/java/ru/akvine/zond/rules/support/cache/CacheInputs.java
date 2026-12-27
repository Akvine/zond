package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SwitchStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Обратный обход от результата. Использование параметра только в журнале не меняет ключ кеша. */
public record CacheInputs(Set<Integer> positions, boolean tenantContext, List<MethodCallExpr> loads) {
    private static final int MAX_CALLS = 24;
    private static final int MAX_NODES = 1024;
    private static final int MAX_DEPTH = 6;
    private static final Set<String> TENANT_METHODS = Set.of("getTenantId", "currentTenant", "getCurrentTenant",
            "currentTenantId", "getCurrentTenantId", "getOrganizationId", "getCompanyId");

    public static CacheInputs of(Review scan, MethodDeclaration method) {
        Index index = scan.context().indexes().module(Index.class, Index::new);
        return index.find(scan, method);
    }

    public static final class Index {
        private final Map<MethodDeclaration, CacheInputs> results = new IdentityHashMap<>();

        private synchronized CacheInputs find(Review scan, MethodDeclaration method) {
            return results.computeIfAbsent(method, root -> new Analyzer(scan).inputs(root, 0));
        }
    }

    public static final class Analyzer {
        private final Review scan;
        private final Map<MethodDeclaration, CacheInputs> summaries = new IdentityHashMap<>();
        private final Set<MethodDeclaration> active = Collections.newSetFromMap(new IdentityHashMap<>());
        private int budget = MAX_NODES;

        private Analyzer(Review scan) {
            this.scan = scan;
        }

        private CacheInputs inputs(MethodDeclaration method, int depth) {
            CacheInputs ready = summaries.get(method);
            if (ready != null) {
                return ready;
            }
            if (depth > MAX_DEPTH || summaries.size() >= MAX_CALLS || !active.add(method)) {
                return null;
            }
            Trace flow = new Trace(method, depth);
            List<ReturnStmt> returns = method.findAll(ReturnStmt.class, statement ->
                    statement.getExpression().isPresent() && !Nodes.isInNestedScope(statement, method)
                            && !ConstantValues.isUnreachable(statement, method));
            boolean alternative = returns.stream().map(result -> result.getExpression().orElseThrow())
                    .distinct().limit(2).count() > 1;
            for (ReturnStmt result : returns) {
                flow.follow(result.getExpression().orElseThrow(), 0);
                if (alternative) {
                    flow.guards(result);
                }
            }
            active.remove(method);
            CacheInputs inputs = new CacheInputs(Set.copyOf(flow.used), flow.context, List.copyOf(flow.loads));
            summaries.put(method, inputs);
            return inputs;
        }

        public final class Trace {
            private final List<MethodCallExpr> loads = new ArrayList<>();
            private final Set<Integer> used = new HashSet<>();
            private final Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            private final MethodDeclaration method;
            private final int depth;
            private boolean context;

            private Trace(MethodDeclaration method, int depth) {
                this.method = method;
                this.depth = depth;
            }

            private void guards(ReturnStmt result) {
                Node parent = result.getParentNode().orElse(null);
                while (parent != null && parent != method) {
                    if (parent instanceof IfStmt branch) {
                        follow(branch.getCondition(), 0);
                    } else if (parent instanceof SwitchStmt choice) {
                        follow(choice.getSelector(), 0);
                    }
                    parent = parent.getParentNode().orElse(null);
                }
            }

            private void follow(Node node, int level) {
                if (level > 64 || budget-- <= 0 || !visited.add(node)) {
                    return;
                }
                if (node instanceof NameExpr name) {
                    Node declaration = LocalTypes.findDeclaration(name).orElse(null);
                    if (declaration instanceof Parameter input && input.getParentNode().orElse(null) == method
                            && !ConstantValues.isReassigned(input)) {
                        used.add(method.getParameters().indexOf(input));
                    } else if (declaration instanceof VariableDeclarator local
                            && LocalTypes.stableLocal(name).isPresent()) {
                        local.getInitializer().ifPresent(value -> follow(value, level + 1));
                    }
                } else if (node instanceof MethodCallExpr call) {
                    invocation(call, level);
                } else {
                    for (Node child : node.getChildNodes()) {
                        follow(child, level + 1);
                    }
                }
            }

            private void invocation(MethodCallExpr call, int level) {
                call.getScope().ifPresent(value -> follow(value, level + 1));
                if (TENANT_METHODS.contains(call.getNameAsString()) && call.getArguments().isEmpty()) {
                    String receiver = (Evidence.receiver(call) + Evidence.receiverType(call)).toLowerCase(Locale.ROOT);
                    context |= receiver.contains("tenant") || receiver.contains("context");
                }
                if (CacheRepository.isRead(call)) {
                    loads.add(call);
                    for (Node argument : call.getArguments()) {
                        follow(argument, level + 1);
                    }
                    return;
                }
                MethodDeclaration target = Evidence.target(scan, call)
                        .filter(candidate -> candidate.getBody().isPresent() && !candidate.getType().isVoidType()
                                && candidate.getParameters().size() == call.getArguments().size()
                                && candidate.getParameters().stream().noneMatch(Parameter::isVarArgs))
                        .orElse(null);
                CacheInputs nested = target == null ? null : inputs(target, depth + 1);
                if (nested != null) {
                    context |= nested.tenantContext();
                    for (MethodCallExpr read : nested.loads()) {
                        if (loads.size() < MAX_CALLS && !loads.contains(read)) {
                            loads.add(read);
                        }
                    }
                }
                for (int i = 0; i < call.getArguments().size(); i++) {
                    if (nested == null || nested.positions().contains(i)) {
                        follow(call.getArgument(i), level + 1);
                    }
                }
            }
        }
    }
}
