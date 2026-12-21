package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;
import java.util.Optional;

/** Простой Spring-компонент с однозначным квалификатором и конструктором из присваиваний. */
public final class ProviderInitialization {
    private ProviderInitialization() {
    }

    public static Optional<List<MethodDeclaration>> callbacks(MethodCallExpr call) {
        if (!call.getNameAsString().equals("getObject") || call.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression receiver = call.getScope().get();
        if (!LibraryTypes.isType(receiver, "org.springframework.beans.factory.ObjectProvider")) {
            return Optional.empty();
        }
        Type argument = LibraryTypes.declared(receiver).flatMap(type -> LibraryTypes.argument(type, 0)).orElse(null);
        Expression qualifier = qualifier(receiver).orElse(null);
        if (argument == null || qualifier == null || !argument.isClassOrInterfaceType()
                || !(ProjectDeclarations.of(call).find(argument.asString(), call).orElse(null)
                instanceof ClassOrInterfaceDeclaration component)
                || component.isAbstract() || component.isInterface() || !component.getExtendedTypes().isEmpty()
                || component.getImplementedTypes().stream().anyMatch(type -> type.getNameAsString().equals("InitializingBean"))
                || Annotations.find(component, "Component").flatMap(ProviderInitialization::value)
                        .filter(qualifier::equals).isEmpty()
                || !simpleConstruction(component, call.getArguments().size())) {
            return Optional.empty();
        }
        return Optional.of(component.getMethods().stream()
                .filter(method -> Annotations.has(method, "PostConstruct")).toList());
    }

    private static Optional<Expression> qualifier(Expression receiver) {
        if (!(LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator field)) {
            return Optional.empty();
        }
        ClassOrInterfaceDeclaration owner = field.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner != null && owner.getConstructors().size() == 1) {
            ConstructorDeclaration constructor = owner.getConstructors().getFirst();
            List<AssignExpr> assignments = constructor.getBody().findAll(AssignExpr.class,
                    assign -> LocalTypes.findDeclaration(assign.getTarget()).orElse(null) == field);
            if (assignments.size() == 1 && LocalTypes.findDeclaration(assignments.getFirst().getValue()).orElse(null)
                    instanceof Parameter parameter) {
                return Annotations.find(parameter, "Qualifier").flatMap(ProviderInitialization::value);
            }
        }
        return Optional.empty();
    }

    private static Optional<Expression> value(AnnotationExpr annotation) {
        return annotation.toSingleMemberAnnotationExpr().map(SingleMemberAnnotationExpr::getMemberValue)
                .filter(expression -> expression.isStringLiteralExpr() || expression.isFieldAccessExpr());
    }

    private static boolean simpleConstruction(ClassOrInterfaceDeclaration type, int arity) {
        if (type.getFields().stream().filter(field -> !field.isStatic())
                .anyMatch(field -> !field.getAnnotations().isEmpty() || field.getVariables().stream()
                        .anyMatch(variable -> variable.getInitializer().isPresent()))
                || type.getMembers().stream().anyMatch(member -> member instanceof InitializerDeclaration init && !init.isStatic())) {
            return false;
        }
        List<ConstructorDeclaration> candidates = type.getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == arity).toList();
        return candidates.size() == 1 && candidates.getFirst().getBody().getStatements().stream()
                .allMatch(statement -> statement.isExpressionStmt()
                        && statement.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                        && assignment.getTarget().isFieldAccessExpr()
                        && assignment.getTarget().asFieldAccessExpr().getScope().isThisExpr()
                        && assignment.getValue().isNameExpr());
    }
}
