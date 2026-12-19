package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import ru.akvine.zond.loaders.ProjectDeclarations;

/** Запись фиксируется до выхода из внешнего метода с исключением. */
public final class IndependentWrites {
    private static final Set<String> RUNTIME = Set.of("RuntimeException", "IllegalStateException",
            "IllegalArgumentException", "NullPointerException", "UnsupportedOperationException",
            "ArithmeticException", "IndexOutOfBoundsException", "NumberFormatException");
    private static final Set<String> EXCLUDE = Set.of("noRollbackFor", "noRollbackForClassName", "dontRollbackOn");
    private static final Set<String> INCLUDE = Set.of("rollbackFor", "rollbackForClassName", "rollbackOn");
    private final Review scan;
    private final Map<String, String> aliases;
    private final SpringConditions conditions;

    public IndependentWrites(Review scan) {
        this.scan = scan;
        this.aliases = TransactionFacts.managerAliases(scan);
        this.conditions = SpringConditions.of(scan.context());
    }

    public void inspect() {
        scan.methods().filter(method -> method.getBody().isPresent() && !method.isPrivate() && !method.isStatic())
                .forEach(method -> {
                    for (Statement statement : method.getBody().orElseThrow().getStatements()) {
                        if (statement instanceof ThrowStmt fail && fail.getExpression() instanceof ObjectCreationExpr ex) {
                            inspectExit(method, fail, ex.getType().getNameAsString());
                            break;
                        }
                    }
                });
    }

    public boolean inactive(MethodDeclaration method) {
        return conditions.match(method) == SpringConditions.Match.NO
                || method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                && conditions.match(owner) == SpringConditions.Match.NO;
    }

    public String manager(MethodDeclaration method) {
        String name = TransactionFacts.namedManager(method);
        return aliases.getOrDefault(name, name);
    }

    public void inspectExit(MethodDeclaration method, ThrowStmt fail, String exception) {
        AnnotationExpr tx = TransactionalAnnotations.transactionOf(method).orElse(null);
        if (tx == null || TransactionalAnnotations.supportsOnly(tx) || inactive(method)
                || !rollsBack(tx, method, exception)) {
            return;
        }
        String manager = manager(method);
        Map<MethodDeclaration, Integer> visited = new IdentityHashMap<>();
        for (MethodCallExpr call : Evidence.inside(method).filter(c -> Evidence.before(c, fail)).toList()) {
            String detail = independent(call, manager, 0, visited);
            if (detail != null) {
                scan.report(call, detail + ". Откат внешней транзакции при " + exception + " может не отменить эту запись");
            }
        }
    }

    /** Переходим только по однозначным синхронным вызовам, без неоднозначной обработки исключения. */
    public String independent(MethodCallExpr call, String outer, int depth,
                              Map<MethodDeclaration, Integer> visited) {
        if (depth > 5 || CodeContexts.isDeferred(call) || call.findAncestor(TryStmt.class).isPresent()
                || TransactionScopes.enclosingCallback(call).isPresent()) {
            return null;
        }
        MethodDeclaration target = Evidence.target(scan, call).orElse(null);
        if (target == null || target.getBody().isEmpty() || inactive(target)) {
            return null;
        }
        if (TransactionScopes.throughProxy(call, target)) {
            if (TransactionScopes.isAsync(target)) {
                return null;
            }
            AnnotationExpr tx = TransactionalAnnotations.findEffective(target).orElse(null);
            if (tx != null) {
                if (TransactionalAnnotations.excludesTransaction(tx)) {
                    return null;
                }
                String other = manager(target);
                boolean separate = !outer.isEmpty() && !other.isEmpty() && !other.equals(outer);
                if (separate && (TransactionalAnnotations.mandatory(tx) || TransactionalAnnotations.supportsOnly(tx))) {
                    return null;
                }
                boolean fresh = TransactionFacts.requiresNew(target);
                if (fresh || separate) {
                    if (alwaysRollsBack(target, tx)) {
                        return null;
                    }
                    String reason = fresh ? "открывает REQUIRES_NEW" : "использует " + other + " вместо " + outer;
                    return TransactionFacts.writePath(scan, target, 4)
                            .map(path -> path + " " + reason).orElse(null);
                }
            }
        }
        if (visited.getOrDefault(target, Integer.MAX_VALUE) <= depth) {
            return null;
        }
        visited.put(target, depth);
        for (MethodCallExpr nested : Evidence.inside(target).toList()) {
            String detail = independent(nested, outer, depth + 1, visited);
            if (detail != null) {
                return target.getNameAsString() + " → " + detail;
            }
        }
        return null;
    }

    public static boolean alwaysRollsBack(MethodDeclaration method, AnnotationExpr annotation) {
        List<Statement> statements = method.getBody().orElseThrow().getStatements();
        if (statements.isEmpty() || !(statements.getLast() instanceof ThrowStmt fail)
                || !(fail.getExpression() instanceof ObjectCreationExpr exception)) {
            return false;
        }
        return method.findAll(ReturnStmt.class).stream()
                .noneMatch(exit -> Nodes.enclosingCallable(exit).orElse(null) == method)
                && rollsBack(annotation, method, exception.getType().getNameAsString());
    }

    public static boolean rollsBack(AnnotationExpr tx, MethodDeclaration method, String exception) {
        List<String> hierarchy = new ArrayList<>();
        hierarchy.add(exception);
        ProjectDeclarations declarations = ProjectDeclarations.of(method);
        declarations.find(exception, method).ifPresent(type -> {
            for (TypeDeclaration<?> parent : declarations.ancestors(type)) {
                hierarchy.add(parent.getNameAsString());
            }
            if (type.isClassOrInterfaceDeclaration()) {
                type.asClassOrInterfaceDeclaration().getExtendedTypes()
                        .forEach(parent -> hierarchy.add(parent.getNameAsString()));
            }
        });
        boolean unchecked = hierarchy.stream().anyMatch(RUNTIME::contains);
        if (unchecked) {
            hierarchy.add("RuntimeException");
        }
        if (Set.of("FileNotFoundException", "EOFException", "InterruptedIOException").contains(exception)) {
            hierarchy.add("IOException");
        }
        hierarchy.add("Exception");
        hierarchy.add("Throwable");
        List<Expression> excluded = AnnotationValues.expressions(tx, EXCLUDE);
        List<Expression> included = AnnotationValues.expressions(tx, INCLUDE);
        if (excluded.stream().anyMatch(value -> !value.isClassExpr() && !value.isStringLiteralExpr())) {
            return false;
        }
        for (String parent : hierarchy) {
            if (TransactionalAnnotations.matches(parent, excluded)) {
                return false;
            }
            if (TransactionalAnnotations.matches(parent, included)) {
                return true;
            }
        }
        return unchecked;
    }
}
