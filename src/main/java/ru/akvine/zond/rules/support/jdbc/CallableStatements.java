package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.Position;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryBindingPath;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Следует за экземпляром от prepareCall через локальные псевдонимы и однозначные делегаты привязки. */
public final class CallableStatements {
    private static final int MAX_DEPTH = 4;
    private static final int MAX_HELPERS = 24;

    public enum Kind {
        INDEX, MISSING, EARLY_READ, DIRECTION, REUSE
    }

    public record Problem(Kind kind, MethodCallExpr creation, MethodCallExpr site, String detail) {
        public void report(Review scan) {
            if (scan.explainPaths()) {
                scan.report(site.getName(), detail, List.of(scan.step(creation, "Подготовлен вызов процедуры", 0),
                        scan.step(site, "Использование CallableStatement", 0)));
            } else {
                scan.report(site.getName(), detail);
            }
        }
    }

    public record Index(List<Problem> problems) {
    }

    private final Review scan;
    private final RoutineBindings state;
    private int helpers;

    private CallableStatements(Review scan, RoutineBindings state) {
        this.scan = scan;
        this.state = state;
    }

    public static void inspect(Review scan, Kind kind) {
        if (scan.calls("prepareCall").findAny().isEmpty()) {
            return;
        }
        DbSchema schema = DbSchema.of(scan.context());
        Index index = scan.context().indexes().module(Index.class, () -> analyze(scan, schema));
        index.problems().stream().filter(issue -> issue.kind() == kind).forEach(issue -> issue.report(scan));
    }

    private static Index analyze(Review scan, DbSchema schema) {
        RoutineDeclarations declarations = new RoutineDeclarations(schema);
        List<Problem> problems = new ArrayList<>();
        scan.calls("prepareCall").filter(call -> !call.getArguments().isEmpty())
                .filter(call -> call.getScope().filter(JdbcHandles::connection).isPresent())
                .forEach(creation -> analyze(scan, creation, declarations, problems));
        return new Index(List.copyOf(problems));
    }

    private static void analyze(Review scan, MethodCallExpr creation, RoutineDeclarations declarations,
                                List<Problem> problems) {
        Node owner = Nodes.enclosingCallable(creation).orElse(null);
        if (owner == null || ConstantValues.isUnreachable(creation, owner)) {
            return;
        }
        Node scope = creation.findAncestor(LambdaExpr.class).filter(lambda -> Nodes.isInside(lambda, owner))
                .map(Node.class::cast).orElse(owner);
        QueryVariants engine = new QueryVariants();
        QueryFragments queries = engine.alternatives(creation.getArgument(0));
        for (QueryFragments.Variant variant : queries.variants()) {
            declarations.parse(variant.text(), creation).ifPresent(signature -> {
                QueryBindingPath path = new QueryBindingPath(engine, variant);
                RoutineBindings state = new RoutineBindings(signature, path, creation, problems);
                new CallableStatements(scan, state).visit(scope, creation, 0);
            });
        }
    }

    private void visit(Node owner, Node statement, int depth) {
        JdbcReceivers.Scope handles = new JdbcReceivers.Scope(owner);
        List<MethodCallExpr> calls = owner.findAll(MethodCallExpr.class).stream()
                .filter(call -> !Nodes.isInNestedScope(call, owner))
                .sorted(Comparator.comparing(call -> call.getEnd().orElse(Position.HOME))).toList();
        for (MethodCallExpr event : calls) {
            if (statement == event || ConstantValues.isUnreachable(event, owner)
                    || depth == 0 && !state.reachable(event)) {
                continue;
            }
            if (same(handles.receiver(event), statement)) {
                state.apply(event, Branches.isGuardedOnNormalPath(event, owner));
                continue;
            }
            for (int i = 0; i < event.getArguments().size(); i++) {
                if (same(handles.origin(event.getArgument(i)), statement)) {
                    follow(event, i, depth);
                    break;
                }
            }
        }
    }

    private static boolean same(Node source, Node statement) {
        return source == statement || JdbcReceivers.valueOf(source) == statement;
    }

    private void follow(MethodCallExpr event, int parameter, int depth) {
        if (depth >= MAX_DEPTH || ++helpers > MAX_HELPERS) {
            state.escape();
            return;
        }
        List<MethodDeclaration> targets = scan.graph().targetsOf(event);
        if (targets.size() != 1) {
            state.escape();
            return;
        }
        MethodDeclaration target = targets.getFirst();
        if (target.getBody().isEmpty() || parameter >= target.getParameters().size()
                || !target.isPrivate() && !target.isStatic() && !target.isFinal()
                && target.findAncestor(ClassOrInterfaceDeclaration.class)
                        .filter(ClassOrInterfaceDeclaration::isFinal).isEmpty()) {
            state.escape();
            return;
        }
        Parameter handle = target.getParameter(parameter);
        if (!LibraryTypes.isType(handle.getType(), "java.sql.CallableStatement")
                && !LibraryTypes.isType(handle.getType(), "java.sql.PreparedStatement")) {
            state.escape();
            return;
        }
        visit(target, handle, depth + 1);
    }
}
