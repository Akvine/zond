package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NonEmptyLists;
import ru.akvine.zond.rules.support.StreamContract;
import ru.akvine.zond.rules.support.Types;

/** groupingBy создаёт ключ на первом элементе, но downstream-коллектор может отбросить и этот элемент. */
public final class NonEmptyGroups {
    private NonEmptyGroups() {
    }

    public static boolean proven(Expression group, MethodCallExpr use) {
        Node root = LocalTypes.findDeclaration(group).orElse(null);
        Expression groups = root == null ? null : ElementTypes.collectionOf(root).orElse(null);
        if (groups != null && LocalTypes.initialExpression(groups) instanceof MethodCallExpr collect && grouping(collect)
                && (!(groups instanceof NameExpr name) || untouched(name, collect))) {
            return FirstElementGuard.unchangedSinceBinding(group, use);
        }
        if (root instanceof Parameter parameter && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                && method.isPrivate() && method.getParameters().stream().noneMatch(Parameter::isVarArgs)
                && !ConstantValues.isReassigned(parameter)) {
            return FirstElementGuard.unchangedSinceBinding(group, use) && everyCaller(method, parameter);
        }
        return root != null && GroupSources.nonEmptyValue(group, use);
    }

    /** Рассматриваем все вызовы из файла. При ссылке на метод или неизвестном аргументе доказательство теряется. */
    public static boolean everyCaller(MethodDeclaration method, Parameter parameter) {
        CompilationUnit unit = method.findCompilationUnit().orElse(null);
        String name = method.getNameAsString();
        int slot = method.getParameters().indexOf(parameter);
        if (unit == null || slot < 0 || !method.getAnnotations().isEmpty()
                || unit.findFirst(MethodReferenceExpr.class, reference -> reference.getIdentifier().equals(name)).isPresent()
                || unit.findFirst(StringLiteralExpr.class, text -> text.asString().equals(name)).isPresent()) {
            return false;
        }
        int callers = 0;
        boolean bound = false;
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class, candidate -> candidate.getNameAsString().equals(name)
                && candidate.getArguments().size() == method.getParameters().size())) {
            if (++callers > 32) {
                return false;
            }
            MethodDeclaration target = CallFrame.declared(call);
            if (target != null) {
                if (!sameDeclaration(method, target)) {
                    continue;
                }
                bound = true;
            }
            Expression value = Nodes.unwrap(call.getArgument(slot));
            if (!(ListGetFirstWithoutCheckRule.fixedList(value) || NonEmptyLists.nonEmptyFactory(value)
                    || GroupSources.nonEmptyValue(value, call))) {
                return false;
            }
        }
        return bound;
    }

    public static boolean sameDeclaration(MethodDeclaration method, MethodDeclaration other) {
        if (method == other) {
            return true;
        }
        return method.getRange().isPresent() && method.getRange().equals(other.getRange())
                && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                && other.getParentNode().orElse(null) instanceof TypeDeclaration<?> type
                && owner.getFullyQualifiedName().isPresent()
                && owner.getFullyQualifiedName().equals(type.getFullyQualifiedName());
    }

    public static boolean grouping(MethodCallExpr collect) {
        if (!collect.getNameAsString().equals("collect") || collect.getArguments().size() != 1
                || !(Nodes.unwrap(collect.getArgument(0)) instanceof MethodCallExpr collector)
                || !Evidence.named(collector, "groupingBy", "groupingByConcurrent") || !standard(collector)
                || collector.getArguments().isEmpty() || collector.getArguments().size() > 3
                || !StreamContract.onStream(collect)) {
            return false;
        }
        return collector.getArguments().size() == 1 || keepsElements(collector.getArguments().getLast().orElseThrow());
    }

    public static boolean standard(MethodCallExpr collector) {
        return collector.getScope().isPresent() ? LibrarySymbols.on(collector, "java.util.stream.Collectors")
                : !Types.isDeclaredInProject(collector) && collector.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream()).noneMatch(item -> item.isStatic() && !item.isAsterisk()
                        && item.getName().getIdentifier().equals(collector.getNameAsString())
                        && !item.getNameAsString().startsWith("java.util.stream.Collectors."));
    }

    public static boolean keepsElements(Expression expression) {
        Expression current = expression;
        for (int step = 0; step < 8; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call) || !standard(call)) {
                return false;
            }
            if (Evidence.named(call, "toList", "toUnmodifiableList") && call.getArguments().isEmpty()) {
                return true;
            }
            if (!call.getNameAsString().equals("mapping") || call.getArguments().size() != 2) {
                return false;
            }
            current = call.getArgument(1);
        }
        return false;
    }

    /** Не переносим гарантию через замену группы или передачу карты неизвестному методу. */
    public static boolean untouched(NameExpr groups, MethodCallExpr collect) {
        Node root = LocalTypes.aliasRoot(groups).orElse(null);
        Node scope = Nodes.localBindingScope(groups).orElse(null);
        if (root == null || scope == null) {
            return false;
        }
        return scope.findFirst(NameExpr.class, name -> Evidence.between(collect, name, groups)
                && LocalTypes.aliasRoot(name).orElse(null) == root
                && !(name.getParentNode().orElse(null) instanceof MethodCallExpr call && call.getScope().orElse(null) == name
                && observation(call))).isEmpty();
    }

    public static boolean observation(MethodCallExpr read) {
        if (Evidence.named(read, "size", "isEmpty", "containsKey", "containsValue")) {
            return true;
        }
        return read.getNameAsString().equals("values") && read.getArguments().isEmpty()
                && read.getParentNode().orElse(null) instanceof ForEachStmt loop && loop.getIterable() == read
                && NonEmptyLists.readOnly(loop.getBody(), loop.getVariableDeclarator());
    }
}
