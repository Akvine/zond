package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;

/** Простой внутренний держатель лишь связывает аргументы с полями. Любое действие требует отдельного анализа. */
public final class ConstructorContainment {
    private ConstructorContainment() {
    }

    public static Node publicationSite(Node escape) {
        Node holder = escape.getParentNode().orElse(null);
        return holder instanceof ObjectCreationExpr || holder instanceof MethodCallExpr ? holder : escape;
    }

    public static boolean retained(Node site, ConstructorDeclaration owner) {
        if (!(site instanceof ObjectCreationExpr creation) || creation.getAnonymousClassBody().isPresent()
                || !(creation.getParentNode().orElse(null) instanceof AssignExpr assignment)
                || assignment.getValue() != creation || !assignment.getTarget().isFieldAccessExpr()
                || !assignment.getTarget().asFieldAccessExpr().getScope().isThisExpr()
                || !(owner.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)) {
            return false;
        }
        String field = assignment.getTarget().asFieldAccessExpr().getNameAsString();
        if (type.getFieldByName(field).filter(member -> member.isPrivate() && member.isFinal() && !member.isStatic()).isEmpty()
                || owner.getBody().getStatements().getLast().orElse(null) != assignment.getParentNode().orElse(null)) {
            return false;
        }
        ClassOrInterfaceDeclaration helper = ProjectDeclarations.of(creation).find(creation.getType().getNameAsString(), creation)
                .filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast).orElse(null);
        if (helper == null || !helper.isStatic() || helper.getParentNode().orElse(null) != type
                || !helper.getExtendedTypes().isEmpty() || !helper.getTypeParameters().isEmpty()
                || helper.getMembers().stream().anyMatch(member -> member.isInitializerDeclaration())
                || helper.getFields().stream().flatMap(member -> member.getVariables().stream())
                .anyMatch(variable -> variable.getInitializer().isPresent())) {
            return false;
        }
        List<ConstructorDeclaration> candidates = helper.getConstructors().stream()
                .filter(candidate -> candidate.getParameters().size() == creation.getArguments().size()).toList();
        return candidates.size() == 1 && writesOnlyToFields(helper, candidates.getFirst());
    }

    public static boolean writesOnlyToFields(ClassOrInterfaceDeclaration type, ConstructorDeclaration constructor) {
        if (constructor.getParameters().stream().anyMatch(parameter -> parameter.isVarArgs())) {
            return false;
        }
        for (Statement statement : constructor.getBody().getStatements()) {
            if (!statement.isExpressionStmt()
                    || !(statement.asExpressionStmt().getExpression() instanceof AssignExpr assignment)
                    || assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                return false;
            }
            Expression value = assignment.getValue();
            Expression target = assignment.getTarget();
            if (!value.isNameExpr() || !target.isFieldAccessExpr()
                    || !target.asFieldAccessExpr().getScope().isThisExpr()
                    || constructor.getParameterByName(value.asNameExpr().getNameAsString()).isEmpty()) {
                return false;
            }
            FieldDeclaration field = type.getFieldByName(target.asFieldAccessExpr().getNameAsString()).orElse(null);
            if (field == null || field.isStatic()) {
                return false;
            }
        }
        return true;
    }
}
