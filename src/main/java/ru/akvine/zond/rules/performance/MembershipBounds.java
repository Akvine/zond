package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** У верхней границы копии и размера живого представления разные условия применимости. */
public final class MembershipBounds {
    private static final Set<String> READS = Set.of("contains", "containsValue", "containsKey", "get",
            "indexOf", "lastIndexOf", "isEmpty", "size", "stream", "parallelStream", "remove", "removeIf");
    private final List<SourceFile> sources;

    public MembershipBounds(List<SourceFile> sources) {
        this.sources = sources;
    }

    public boolean smallCopy(VariableDeclarator target, Expression input, Node search) {
        if (input instanceof MethodCallExpr call && call.getNameAsString().equals("copyOf")
                && call.getArguments().size() == 1 && (LibrarySymbols.on(call, "java.util.List")
                || LibrarySymbols.on(call, "java.util.Map"))) {
            return IterationBounds.isSmallSource(call.getArgument(0));
        }
        if (!(input instanceof ObjectCreationExpr copy) || copy.getAnonymousClassBody().isPresent()
                || !(target.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return false;
        }
        if (!copy.getArguments().isEmpty() && (copy.getArguments().size() != 1
                || !initiallySmall(copy.getArgument(0)))) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(target).orElse(null);
        if (scope == null) {
            return false;
        }
        long size = copy.getArguments().isEmpty() ? 0 : IterationBounds.upperBound(copy.getArgument(0), 8);
        Node loop = Loops.enclosingIteration(search).orElse(null);
        for (NameExpr use : scope.findAll(NameExpr.class, name -> name.getNameAsString().equals(target.getNameAsString()))) {
            boolean sameLoop = loop != null && Nodes.isInside(use, loop);
            if (Nodes.isInside(use, search) || !sameLoop && !Evidence.between(target, use, search)
                    || LocalTypes.findDeclaration(use).orElse(null) != target) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call) || call.getScope().orElse(null) != use) {
                return false;
            }
            if (READS.contains(call.getNameAsString())) {
                continue;
            }
            if (!call.getNameAsString().equals("add") || Loops.isRepeated(call)
                    || size < 0 || !IterationBounds.isSmallBound(size + 1)) {
                return false;
            }
            size++;
        }
        return true;
    }

    /** Единственное присваивание до входа в обход должно безусловно выполняться в том же блоке. */
    public boolean shortAssignment(Node anchor, MethodCallExpr call) {
        if (!(anchor instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isFinal()) {
            return false;
        }
        Node scope = Nodes.invocationOwner(call).orElse(null);
        if (scope == null || scope.findCompilationUnit().orElse(null) != variable.findCompilationUnit().orElse(null)) {
            return false;
        }
        AssignExpr write = null;
        for (AssignExpr assignment : scope.findAll(AssignExpr.class)) {
            if (LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) != variable) {
                continue;
            }
            if (write != null || assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                return false;
            }
            write = assignment;
        }
        return write != null && write.getParentNode().orElse(null) instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) instanceof BlockStmt block
                && Nodes.isInside(call, block) && Evidence.before(statement, call)
                && IterationBounds.isSmallSource(write.getValue());
    }

    public boolean initiallySmall(Expression input) {
        if (input instanceof MethodCallExpr call && MembershipSources.arrayView(call)) {
            Expression value = call.getArgument(0);
            if (LocalTypes.aliasRoot(value).orElse(null) instanceof Parameter parameter && parameter.isVarArgs()) {
                return !largeArgument(parameter);
            }
            return IterationBounds.isSmallSource(call) || smallArray(value);
        }
        return IterationBounds.isSmallSource(input);
    }

    public boolean smallArray(Expression argument) {
        Expression value = LocalTypes.aliasReference(argument);
        Node declaration = LocalTypes.findDeclaration(value).orElse(null);
        if (declaration instanceof Parameter parameter && parameter.isVarArgs()) {
            return !largeArgument(parameter);
        }
        return IterationBounds.isSmallSource(value);
    }

    // Нельзя считать весь массив коротким только из-за объявления String... names.
    public boolean largeArgument(Parameter parameter) {
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration target)) {
            return false;
        }
        int position = target.getParameters().size() - 1;
        for (CallGraph.Call edge : CallGraph.incoming(sources).uniqueCallsTo(target)) {
            MethodCallExpr call = edge.site();
            int count = call.getArguments().size() - position;
            if (count > 0 && !IterationBounds.isSmallBound(count)) {
                return true;
            }
            if (count == 1) {
                Expression value = Nodes.unwrap(call.getArgument(position));
                boolean array = value.isArrayCreationExpr() || LocalTypes.typeOf(value).orElse("").endsWith("[]")
                        || value instanceof MethodCallExpr factory && factory.getNameAsString().equals("toArray");
                if (array && !IterationBounds.isSmallSource(value)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean shortSlice(MethodCallExpr slice) {
        long left = IterationBounds.nonNegative(slice.getArgument(0));
        long right = IterationBounds.nonNegative(slice.getArgument(1));
        return left >= 0 && right >= left && IterationBounds.isSmallBound(right - left);
    }
}
