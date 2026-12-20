package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.ReferenceType;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Достижимые выходы проверяемых исключений. Неизвестный вызов оставляет в силе объявленный контракт. */
public final class CheckedExceptionPaths {
    private static final int MAX_DEPTH = 8;
    private static final int MAX_DELEGATES = 64;
    private final Map<MethodDeclaration, List<Exit>> memo = new IdentityHashMap<>();
    private final Map<CatchClause, Map<String, Exit>> intercepted = new IdentityHashMap<>();
    private final Set<MethodDeclaration> active = Collections.newSetFromMap(new IdentityHashMap<>());

    public record Exit(String type, boolean checked) {
    }

    private CheckedExceptionPaths() {
    }

    public static List<Exit> escaping(MethodDeclaration method) {
        return new CheckedExceptionPaths().inspect(method);
    }

    private List<Exit> inspect(MethodDeclaration method) {
        if (memo.containsKey(method)) {
            return memo.get(method);
        }
        List<ReferenceType> declared = method.getThrownExceptions().stream()
                .filter(type -> ExceptionKinds.of(type) != ExceptionKinds.Kind.UNCHECKED)
                .filter(type -> method.getTypeParameters().stream().noneMatch(parameter ->
                        parameter.getNameAsString().equals(LocalTypes.typeName(type))))
                .toList();
        if (declared.isEmpty()) {
            return List.of();
        }
        if (method.getBody().isEmpty() || method.getBody().get().getStatements().isEmpty()
                || active.size() >= MAX_DEPTH || memo.size() >= MAX_DELEGATES || !active.add(method)) {
            return declared.stream().map(CheckedExceptionPaths::contract).toList();
        }
        try {
            Map<String, Exit> exits = new LinkedHashMap<>();
            collect(method, declared, exits);
            List<Exit> result = List.copyOf(exits.values());
            memo.put(method, result);
            return result;
        } finally {
            active.remove(method);
        }
    }

    private void collect(MethodDeclaration method, List<ReferenceType> declared, Map<String, Exit> exits) {
        Iterator<Node> nodes = method.getBody().orElseThrow().stream().iterator();
        while (nodes.hasNext()) {
            Node site = nodes.next();
            if (!(site instanceof ThrowStmt || site instanceof MethodCallExpr
                    || site instanceof ObjectCreationExpr || site instanceof TryStmt)) {
                continue;
            }
            if (Nodes.enclosingCallable(site).orElse(null) != method || CodeContexts.isDeferred(site)
                    || ConstantValues.isUnreachable(site, method) || replacedByFinally(site, method)) {
                continue;
            }
            if (site instanceof ThrowStmt thrown) {
                Expression value = Nodes.unwrap(thrown.getExpression());
                if (value.isNullLiteralExpr()) {
                    continue;
                }
                if (value instanceof ObjectCreationExpr creation) {
                    if (ExceptionKinds.of(creation.getType()) != ExceptionKinds.Kind.UNCHECKED) {
                        record(site, contract(creation.getType()), exits);
                    }
                    continue;
                }
                if (rethrow(thrown, value, exits)) {
                    continue;
                }
                String type = LocalTypes.typeOf(value).orElse("");
                if (!type.isEmpty()) {
                    record(site, new Exit(type, ExceptionKinds.ofName(type) == ExceptionKinds.Kind.CHECKED), exits);
                    continue;
                }
            } else if (site instanceof MethodCallExpr call) {
                MethodDeclaration local = localDelegate(call, method);
                if (local != null) {
                    for (Exit exit : inspect(local)) {
                        record(call, exit, exits);
                    }
                    continue;
                }
                Optional<Set<String>> specified = Types.thrownBy(call);
                if (specified.isPresent() && exactContract(specified.get(), declared, call)) {
                    for (String exception : specified.get().stream().sorted().toList()) {
                        record(call, new Exit(exception, ExceptionKinds.ofName(exception) == ExceptionKinds.Kind.CHECKED), exits);
                    }
                    continue;
                }
            } else if (site instanceof ObjectCreationExpr creation) {
                if (creation.getParentNode().orElse(null) instanceof ThrowStmt) {
                    continue;
                }
            } else if (site instanceof TryStmt attempt) {
                if (attempt.getResources().isEmpty()) {
                    continue;
                }
                site = attempt.getTryBlock();
            }
            for (ReferenceType exception : declared) {
                if (site instanceof MethodCallExpr call && InvocationEffects.excludes(call, exception)
                        || site instanceof ObjectCreationExpr creation && excludesConstructor(creation, exception)) {
                    continue;
                }
                record(site, contract(exception), exits);
            }
        }
    }

    private static Exit contract(ReferenceType type) {
        return new Exit(LocalTypes.typeName(type), ExceptionKinds.of(type) == ExceptionKinds.Kind.CHECKED);
    }

    private boolean rethrow(ThrowStmt thrown, Expression value, Map<String, Exit> exits) {
        if (!value.isNameExpr() || !(LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof CatchClause clause)
                || ConstantValues.isReassigned(parameter)) {
            return false;
        }
        Map<String, Exit> caught = intercepted.get(clause);
        if (caught == null || caught.isEmpty()) {
            return false;
        }
        // Для effectively final параметра catch повторно выбрасываются исходные типы из блока try.
        for (Exit actual : caught.values()) {
            record(thrown, actual, exits);
        }
        return true;
    }

    private static boolean exactContract(Set<String> specified, List<ReferenceType> declared, MethodCallExpr call) {
        for (String exception : specified) {
            List<String> chain = ExceptionHierarchy.of(call, exception);
            if (ExceptionHierarchy.unchecked(chain) || ExceptionKinds.ofName(exception) == ExceptionKinds.Kind.UNCHECKED) {
                continue;
            }
            // Параметр типа и неизвестную иерархию нельзя безопасно сужать до произвольного имени.
            if (declared.stream().map(LocalTypes::typeName).noneMatch(chain::contains)) {
                return false;
            }
        }
        return true;
    }

    private void record(Node site, Exit actual, Map<String, Exit> exits) {
        List<String> chain = ExceptionHierarchy.of(site, actual.type());
        if (ExceptionHierarchy.unchecked(chain) || ExceptionKinds.ofName(actual.type()) == ExceptionKinds.Kind.UNCHECKED) {
            return;
        }
        Map<String, Exit> destination = CodeContexts.catchingClause(site, ExceptionHierarchy.caughtBy(chain))
                .map(clause -> intercepted.computeIfAbsent(clause, ignored -> new LinkedHashMap<>()))
                .orElse(exits);
        boolean checked = actual.checked() || chain.contains("Exception");
        destination.merge(actual.type(), new Exit(actual.type(), checked),
                (old, next) -> old.checked() ? old : next);
    }

    // Не подменяем поведением одной реализации вызов через интерфейс или неразрешённую перегрузку.
    private static MethodDeclaration localDelegate(MethodCallExpr call, MethodDeclaration method) {
        if (call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !owner.getExtendedTypes().isEmpty() || !owner.getImplementedTypes().isEmpty()) {
            return null;
        }
        List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(call.getNameAsString()).stream()
                .filter(candidate -> ReturnContracts.accepts(candidate, call.getArguments().size())).toList();
        if (candidates.size() != 1) {
            return null;
        }
        MethodDeclaration candidate = candidates.getFirst();
        if (Annotations.has(candidate, "SneakyThrows") || !candidate.isStatic() && !candidate.isPrivate()
                && !candidate.isFinal() && !owner.isFinal()) {
            return null;
        }
        return candidate;
    }

    private static boolean replacedByFinally(Node site, MethodDeclaration method) {
        for (Node child = site; child != null && child != method; child = child.getParentNode().orElse(null)) {
            if (child.getParentNode().orElse(null) instanceof TryStmt attempt
                    && attempt.getFinallyBlock().orElse(null) != child
                    && attempt.getFinallyBlock().filter(CheckedExceptionPaths::alwaysExits).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private static boolean alwaysExits(Statement statement) {
        if (statement.isThrowStmt() || statement.isReturnStmt()) {
            return true;
        }
        if (statement instanceof BlockStmt block) {
            return !block.getStatements().isEmpty() && alwaysExits(block.getStatement(block.getStatements().size() - 1));
        }
        return statement instanceof IfStmt branch && alwaysExits(branch.getThenStmt())
                && branch.getElseStmt().filter(CheckedExceptionPaths::alwaysExits).isPresent();
    }

    private static boolean excludesConstructor(ObjectCreationExpr creation, ReferenceType exception) {
        synchronized (Types.class) {
            try {
                return Types.resolve(exception).map(type -> InvocationEffects.disjoint(creation.resolve(), type))
                        .orElse(false);
            } catch (RuntimeException | StackOverflowError unavailable) {
                return false;
            }
        }
    }
}
