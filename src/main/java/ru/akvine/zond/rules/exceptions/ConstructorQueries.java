package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryVariants;

import java.util.List;

/** Текст для final-поля берётся из аргумента конструктора, иногда через реализацию диалекта БД. */
public final class ConstructorQueries {
    private ConstructorQueries() {
    }

    public static boolean returnsRow(Expression argument, List<SourceFile> files) {
        if (!(LocalTypes.findDeclaration(argument).orElse(null) instanceof VariableDeclarator variable)
                || variable.getInitializer().isPresent() || !LocalTypes.typeName(variable.getType()).equals("String")
                || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !field.isFinal() || field.isStatic()
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner.getConstructors().size() != 1) {
            return false;
        }
        ConstructorDeclaration constructor = owner.getConstructors().getFirst();
        int index = argumentPosition(variable, constructor);
        if (index < 0) {
            return false;
        }
        boolean found = false;
        ProjectClasses types = ProjectClasses.of(files);
        for (SourceFile file : files) {
            if (file.nodesOf(MethodReferenceExpr.class).stream().anyMatch(reference ->
                    reference.getIdentifier().equals("new") && reference.getScope().toString().equals(owner.getNameAsString()))) {
                return false;
            }
            for (ObjectCreationExpr creation : file.nodesOf(ObjectCreationExpr.class)) {
                if (!creation.getType().getNameAsString().equals(owner.getNameAsString())
                        || types.resolve(creation.getType()).orElse(null) != owner) {
                    continue;
                }
                if (creation.getArguments().size() != constructor.getParameters().size()
                        || !known(creation.getArgument(index), files)) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    private static int argumentPosition(VariableDeclarator field, ConstructorDeclaration constructor) {
        List<AssignExpr> assignments = constructor.findAll(AssignExpr.class, assignment ->
                LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == field);
        if (assignments.size() != 1 || !(assignments.getFirst().getValue() instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter)) {
            return -1;
        }
        return constructor.getParameters().indexOf(parameter);
    }

    private static boolean known(Expression expression, List<SourceFile> files) {
        if (expression instanceof MethodCallExpr call) {
            List<MethodDeclaration> targets = CallGraph.of(files).targetsOf(call).stream()
                    .filter(method -> method.getBody().isPresent()).toList();
            return !targets.isEmpty() && targets.size() <= 8 && targets.stream().allMatch(ConstructorQueries::oneRow);
        }
        return oneRowText(expression);
    }

    private static boolean oneRow(MethodDeclaration method) {
        List<ReturnStmt> results = method.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, method));
        return !results.isEmpty() && results.stream().allMatch(statement -> statement.getExpression()
                .filter(ConstructorQueries::oneRowText).isPresent());
    }

    private static boolean oneRowText(Expression value) {
        QueryFragments result = new QueryVariants(expression ->
                expression instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter
                        ? QueryFragments.text("dynamic_value") : QueryFragments.UNKNOWN).alternatives(value);
        return result.complete() && !result.symbolic() && !result.texts().isEmpty()
                && result.texts().stream().allMatch(text -> (!text.contains("dynamic_value")
                || text.contains("'dynamic_value'") && text.indexOf("dynamic_value") == text.lastIndexOf("dynamic_value"))
                && SingleRowSql.returnsRow(text));
    }
}
