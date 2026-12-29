package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Контракт выбора резервного значения для String и Optional. */
public record StringDefaults(Expression primary, Expression fallback, boolean lazy,
                             boolean primaryRequired, boolean resultRequired) {
    public static StringDefaults of(MethodCallExpr call) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (count == 2 && (name.equals("requireNonNullElse") || name.equals("requireNonNullElseGet"))
                && LibrarySymbols.on(call, "java.util.Objects")) {
            return new StringDefaults(call.getArgument(0), call.getArgument(1), name.endsWith("Get"), false, true);
        }
        if (count != 1 || !(name.equals("orElse") || name.equals("orElseGet")) || call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = LocalTypes.initialExpression(call.getScope().orElseThrow());
        if (!(scope instanceof MethodCallExpr source) || !LibrarySymbols.on(source, "java.util.Optional")) {
            return null;
        }
        boolean lazy = name.equals("orElseGet");
        if (source.getNameAsString().equals("empty") && source.getArguments().isEmpty()) {
            return new StringDefaults(null, call.getArgument(0), lazy, false, false);
        }
        boolean required = source.getNameAsString().equals("of");
        if (source.getArguments().size() == 1 && (required || source.getNameAsString().equals("ofNullable"))) {
            return new StringDefaults(source.getArgument(0), call.getArgument(0), lazy, required, false);
        }
        return null;
    }

    /** Ссылка на локальный метод без параметров. Не выбираем произвольно из одноимённых перегрузок. */
    public static MethodDeclaration supplier(MethodReferenceExpr reference) {
        ClassOrInterfaceDeclaration owner = reference.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null || !reference.getScope().isThisExpr()
                && MethodReferences.scopeType(reference).filter(owner.getNameAsString()::equals).isEmpty()) {
            return null;
        }
        List<MethodDeclaration> targets = DeclaredMembers.of(owner).methods(reference.getIdentifier()).stream()
                .filter(method -> method.getParameters().isEmpty()).toList();
        return targets.size() == 1 && StringBranches.fixedStringMethod(targets.getFirst()) ? targets.getFirst() : null;
    }

    /** Прежнее значение переменной сохраняется только на пути, где оно отлично от null. */
    public static boolean replacedNull(Expression input, Node declaration, Expression earlier) {
        Statement use = input.findAncestor(Statement.class).orElse(null);
        if (use == null || !(use.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        for (int i = 1; i < block.getStatements().size(); i++) {
            if (block.getStatement(i) == use && block.getStatement(i - 1) instanceof IfStmt guard
                    && Evidence.before(earlier, guard)) {
                return replacedNull(guard, declaration);
            }
        }
        return false;
    }

    /** Подмена параметра известна только при единственной записи в начале метода. */
    public static Expression parameterFallback(Parameter parameter, Expression read) {
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || method.getBody().isEmpty() || method.getBody().get().getStatements().isEmpty()
                || !(method.getBody().get().getStatement(0) instanceof IfStmt guard)
                || !Evidence.before(guard, read) || Nodes.isInside(read, guard)) {
            return null;
        }
        AssignExpr write = nullAssignment(guard, parameter);
        if (write == null || method.getBody().get().findFirst(AssignExpr.class, other -> other != write
                && LocalTypes.findDeclaration(other.getTarget()).orElse(null) == parameter).isPresent()) {
            return null;
        }
        return write.getValue();
    }

    public static boolean replacedNull(IfStmt guard, Node declaration) {
        return nullAssignment(guard, declaration) != null;
    }

    public static AssignExpr nullAssignment(IfStmt guard, Node declaration) {
        if (!(Nodes.unwrap(guard.getCondition()) instanceof BinaryExpr relation)
                || relation.getOperator() != BinaryExpr.Operator.EQUALS && relation.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
            return null;
        }
        Expression left = Nodes.unwrap(relation.getLeft());
        Expression right = Nodes.unwrap(relation.getRight());
        Expression variable = left.isNullLiteralExpr() ? right : right.isNullLiteralExpr() ? left : null;
        if (variable == null || LocalTypes.findDeclaration(variable).orElse(null) != declaration) {
            return null;
        }
        Statement update = relation.getOperator() == BinaryExpr.Operator.EQUALS
                ? guard.getThenStmt() : guard.getElseStmt().orElse(null);
        if (update instanceof BlockStmt statements && statements.getStatements().size() == 1) {
            update = statements.getStatement(0);
        }
        if (update != null && update.isExpressionStmt()
                && update.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == declaration) {
            return assignment;
        }
        return null;
    }
}
