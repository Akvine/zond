package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Проверяет, участвуют ли остальные писатели того же поля в протоколе блокировки. */
public final class MapWriters {
    private static final Set<String> WRITES = Set.of("put", "putIfAbsent", "remove", "replace", "merge",
            "compute", "computeIfAbsent", "computeIfPresent", "clear", "putAll", "replaceAll");
    private static final Set<String> ALL_KEYS = Set.of("clear", "putAll", "replaceAll");

    private final SourceFile source;
    private final Map<Node, List<MethodCallExpr>> writers = new IdentityHashMap<>();
    private final Map<FieldDeclaration, BeanLocks> locks = new IdentityHashMap<>();
    private boolean built;

    public MapWriters(SourceFile source) {
        this.source = source;
    }

    public record Conflict(MethodCallExpr read, MethodCallExpr write, MethodCallExpr competing) {
        public String detail() {
            if (competing == null) {
                return "";
            }
            String name = Evidence.method(competing).map(MethodDeclaration::getNameAsString).orElse("");
            return " Критический участок не исключает запись в " + name + "(), строка " + line(competing)
                    + ". Для совпадающего ключа используйте одну атомарную операцию или общую блокировку.";
        }

        public List<Violation.Step> steps(Path file) {
            List<Violation.Step> steps = new ArrayList<>();
            steps.add(new Violation.Step(file, line(read), "чтение записи", 0));
            if (competing != null) {
                steps.add(new Violation.Step(file, line(competing), "возможное изменение без общей блокировки", 1));
            }
            steps.add(new Violation.Step(file, line(write), "действие по прежнему значению", 0));
            return List.copyOf(steps);
        }

        public static int line(Node site) {
            return site.getBegin().map(position -> position.line).orElse(1);
        }
    }

    public Optional<Conflict> race(MethodCallExpr read, MethodCallExpr write) {
        VariableDeclarator field = fieldOf(read);
        if (field == null || !(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || !(declaration.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return SharedState.protectedTogether(read, write) ? Optional.empty() : Optional.of(new Conflict(read, write, null));
        }
        MethodDeclaration method = Evidence.method(read).orElse(null);
        if (method == null) {
            return SharedState.protectedTogether(read, write) ? Optional.empty() : Optional.of(new Conflict(read, write, null));
        }
        BeanLocks monitor = locks.computeIfAbsent(declaration,
                ignored -> new BeanLocks(owner, ParallelPipelines.of(source), declaration.isStatic()));
        Set<String> continuous = monitor.continuous(method, read, write);
        if (!TaskLocks.excludeEachOther(continuous, continuous)) {
            return Optional.of(new Conflict(read, write, null));
        }
        if (!built) {
            index();
        }
        for (MethodCallExpr candidate : writers.getOrDefault(field, List.of())) {
            if (candidate == write || differentKeys(read, candidate)) {
                continue;
            }
            MethodDeclaration writer = Evidence.method(candidate).orElse(null);
            if (writer != null && !ConstantValues.isUnreachable(candidate, writer)
                    && !TaskLocks.excludeEachOther(continuous, monitor.access(writer, candidate, true).held())) {
                return Optional.of(new Conflict(read, write, candidate));
            }
        }
        return Optional.empty();
    }

    public static VariableDeclarator fieldOf(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        if (receiver != null && LocalTypes.aliasRoot(receiver).orElse(null) instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration) {
            return variable;
        }
        return null;
    }

    public static boolean differentKeys(MethodCallExpr read, MethodCallExpr candidate) {
        if (ALL_KEYS.contains(candidate.getNameAsString()) || candidate.getArguments().isEmpty()) {
            return false;
        }
        Object first = ConstantValues.evaluate(read.getArgument(0)).orElse(null);
        Object second = ConstantValues.evaluate(candidate.getArgument(0)).orElse(null);
        return first != null && second != null && first.getClass() == second.getClass() && !first.equals(second);
    }

    public void index() {
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (!WRITES.contains(call.getNameAsString())) {
                continue;
            }
            VariableDeclarator field = fieldOf(call);
            if (field != null) {
                writers.computeIfAbsent(field, ignored -> new ArrayList<>()).add(call);
            }
        }
        built = true;
    }
}
