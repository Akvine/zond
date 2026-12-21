package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.Optional;

/** Прямое чтение поля Map, в том числе через сгенерированный геттер без подключённого classpath. */
public record MapProperty(ClassOrInterfaceDeclaration owner, VariableDeclarator field, Node receiver) {
    public static Optional<MapProperty> read(Expression expression) {
        if (!(expression instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return Optional.empty();
        }
        String property = PropertyAccess.readProperty(call).orElse(null);
        if (property == null) {
            return Optional.empty();
        }
        Node declaration = LocalTypes.findDeclaration(call.getScope().get()).orElse(null);
        if (declaration == null || !(LocalTypes.declaredType(declaration)
                .flatMap(name -> ProjectDeclarations.of(call).find(name, call)).orElse(null)
                instanceof ClassOrInterfaceDeclaration owner)
                || !DirectProperties.directGetter(owner, property, call.getNameAsString())) {
            return Optional.empty();
        }
        return owner.getFieldByName(property).filter(field -> !field.isStatic())
                .flatMap(field -> field.getVariables().stream().filter(variable -> variable.getNameAsString().equals(property))
                        .filter(variable -> LibraryTypes.isType(variable.getType(), "java.util.Map")).findFirst())
                .map(variable -> new MapProperty(owner, variable, declaration));
    }
}
