package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Ошибка уже показана или записана в журнал, все получатели результата обрабатывают null. */
public final class HandledNullResult {
    private static final Set<String> REPORT = Set.of("show", "showError", "showNotification", "open");

    private HandledNullResult() {
    }

    public static boolean verified(CatchClause clause) {
        if (!(Nodes.enclosingCallable(clause).orElse(null) instanceof MethodDeclaration method) || !method.isPrivate()
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)
                || type.getMethodsByName(method.getNameAsString()).size() != 1
                || type.findFirst(MethodReferenceExpr.class, ref -> method.getNameAsString().equals(ref.getIdentifier())).isPresent()
                || !reported(clause, type)) {
            return false;
        }
        boolean found = false;
        for (MethodCallExpr call : type.findAll(MethodCallExpr.class, site -> site.getNameAsString().equals(method.getNameAsString()))) {
            if (MethodCalls.findCallee(call, type).orElse(null) != method
                    || !checked(call) && !checkedSupplier(call, type)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private static boolean reported(CatchClause clause, ClassOrInterfaceDeclaration type) {
        if (new ExceptionCauses(clause).returnsOrLogsFailure()) {
            return true;
        }
        for (Statement statement : clause.getBody().getStatements()) {
            if (!(statement instanceof ExpressionStmt step)) {
                break;
            }
            if (step.getExpression() instanceof MethodCallExpr call && call.getArguments().size() == 1
                    && LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) == clause.getParameter()
                    && MethodCalls.findCallee(call, type).filter(MethodDeclaration::isPrivate)
                    .flatMap(method -> method.findFirst(MethodCallExpr.class, output -> REPORT.contains(output.getNameAsString())))
                    .isPresent()) {
                return true;
            }
        }
        return false;
    }

    private static boolean checked(MethodCallExpr call) {
        if (!(call.getParentNode().orElse(null) instanceof VariableDeclarator local)
                || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr declaration)
                || declaration.getVariables().size() != 1
                || !(declaration.getParentNode().orElse(null) instanceof ExpressionStmt step)
                || !(step.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        List<Statement> statements = block.getStatements();
        for (int i = 0; i + 1 < statements.size(); i++) {
            if (statements.get(i) == step && statements.get(i + 1) instanceof IfStmt branch
                    && Nodes.unwrap(branch.getCondition()) instanceof BinaryExpr test) {
                Expression value = test.getLeft().isNullLiteralExpr() ? test.getRight() : test.getLeft();
                if (!(test.getRight().isNullLiteralExpr() || test.getLeft().isNullLiteralExpr())
                        || LocalTypes.findDeclaration(value).orElse(null) != local) {
                    return false;
                }
                if (test.getOperator() == BinaryExpr.Operator.EQUALS) {
                    return exits(branch.getThenStmt()) && !uses(branch.getThenStmt(), local);
                }
                return test.getOperator() == BinaryExpr.Operator.NOT_EQUALS && branch.getElseStmt().isPresent()
                        && !uses(branch.getElseStmt().get(), local)
                        && statements.subList(i + 2, statements.size()).stream().noneMatch(s -> uses(s, local));
            }
        }
        return false;
    }

    private static boolean exits(Statement statement) {
        if (statement instanceof BlockStmt block && !block.getStatements().isEmpty()) {
            return block.getStatements().getLast().filter(HandledNullResult::exits).isPresent();
        }
        return statement.isReturnStmt() || statement.isThrowStmt();
    }

    private static boolean uses(Node scope, VariableDeclarator local) {
        return scope.findFirst(NameExpr.class, ref -> ref.getNameAsString().equals(local.getNameAsString())
                && LocalTypes.findDeclaration(ref).orElse(null) == local).isPresent();
    }

    private static boolean checkedSupplier(MethodCallExpr call, ClassOrInterfaceDeclaration type) {
        return call.getParentNode().orElse(null) instanceof ExpressionStmt step
                && step.getParentNode().orElse(null) instanceof LambdaExpr lambda
                && lambda.getParentNode().orElse(null) instanceof VariableDeclarator supplier
                && "Supplier".equals(LocalTypes.typeName(supplier.getType()))
                && allUsesChecked(type, supplier, 3);
    }

    // Переносим только явно переданный Supplier через закрытый метод и закрытое поле.
    private static boolean allUsesChecked(ClassOrInterfaceDeclaration type, Node binding, int depth) {
        boolean found = false;
        for (Expression ref : type.findAll(Expression.class, expr -> expr.isNameExpr() || expr.isFieldAccessExpr())) {
            if (LocalTypes.findDeclaration(ref).orElse(null) != binding) {
                continue;
            }
            Node parent = ref.getParentNode().orElse(null);
            if (parent instanceof AssignExpr assignment && assignment.getTarget() == ref) {
                continue;
            }
            if (parent instanceof MethodCallExpr get && get.getScope().orElse(null) == ref
                    && get.getNameAsString().equals("get") && get.getArguments().isEmpty()) {
                if (!checked(get)) {
                    return false;
                }
            } else if (depth == 0 || !forwarded(type, ref, depth - 1)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private static boolean forwarded(ClassOrInterfaceDeclaration type, Expression ref, int depth) {
        Node parent = ref.getParentNode().orElse(null);
        if (parent instanceof AssignExpr write && write.getValue() == ref
                && LocalTypes.findDeclaration(write.getTarget()).orElse(null) instanceof VariableDeclarator field
                && field.getParentNode().orElse(null) instanceof FieldDeclaration owner && owner.isPrivate()) {
            return allUsesChecked(type, field, depth);
        }
        if (parent instanceof MethodCallExpr call) {
            MethodDeclaration callee = MethodCalls.findCallee(call, type).filter(MethodDeclaration::isPrivate).orElse(null);
            if (callee != null && call.getArguments().size() == callee.getParameters().size()) {
                for (int i = 0; i < call.getArguments().size(); i++) {
                    if (call.getArgument(i) == ref) {
                        return allUsesChecked(type, callee.getParameter(i), depth);
                    }
                }
            }
        }
        return false;
    }
}
