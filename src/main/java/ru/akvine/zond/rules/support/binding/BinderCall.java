package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.Optional;
import java.util.Set;

/** Связывание с Environment. Вызов Binder над отдельной программной картой не читает настройки приложения. */
public record BinderCall(String prefix, Target target) {
    private static final String BINDER = "org.springframework.boot.context.properties.bind.Binder";
    private static final String BINDABLE = "org.springframework.boot.context.properties.bind.Bindable";
    private static final String NAME = "org.springframework.boot.context.properties.source.ConfigurationPropertyName";
    private static final String SOURCES = "org.springframework.boot.context.properties.source.ConfigurationPropertySources";
    private static final Set<String> DECORATORS = Set.of("withAnnotations", "withExistingValue", "withSuppliedValue",
            "withBindMethod", "withBindRestrictions");

    /** Для listOf, setOf и mapOf в исходном коде доступен тип элемента. */
    public enum Shape {
        VALUE, ELEMENTS, MAP_VALUES
    }

    public record Target(Type type, Shape shape) {
        public static Target value(Type type) {
            return new Target(type, Shape.VALUE);
        }
    }

    public static Optional<BinderCall> read(MethodCallExpr call, ProjectClasses classes) {
        String method = call.getNameAsString();
        int count = call.getArguments().size();
        if (!(method.equals("bind") || method.equals("bindOrCreate")) || count < 2 || count > 3
                || call.getScope().filter(BinderCall::applicationSource).isEmpty()) {
            return Optional.empty();
        }
        Expression name = LocalTypes.initialExpression(call.getArgument(0));
        if (name instanceof MethodCallExpr of && of.getNameAsString().equals("of")
                && of.getArguments().size() == 1 && MethodCalls.isStaticCallOn(of, NAME)) {
            name = LocalTypes.initialExpression(of.getArgument(0));
        }
        return AnnotationValues.text(name, classes).filter(prefix -> !prefix.isBlank() && !prefix.contains("{"))
                .flatMap(prefix -> target(call.getArgument(1)).map(type -> new BinderCall(prefix, type)));
    }

    public static boolean applicationSource(Expression source) {
        Expression receiver = LocalTypes.initialExpression(source);
        if (receiver instanceof ObjectCreationExpr created) {
            if (!LibraryTypes.isType(created.getType(), BINDER) || created.getArguments().isEmpty()) {
                return false;
            }
            Expression argument = LocalTypes.initialExpression(created.getArgument(0));
            return argument instanceof MethodCallExpr get && get.getNameAsString().equals("get")
                    && MethodCalls.isStaticCallOn(get, SOURCES);
        }
        if (receiver instanceof MethodCallExpr factory && factory.getNameAsString().equals("get")
                && MethodCalls.isStaticCallOn(factory, BINDER)) {
            return true;
        }
        return LibraryTypes.isType(source, BINDER);
    }

    public static Optional<Target> target(Expression expression) {
        Expression argument = LocalTypes.initialExpression(expression);
        for (int step = 0; step < 8; step++) {
            if (argument instanceof ClassExpr literal) {
                return Optional.of(Target.value(literal.getType()));
            }
            if (!(argument instanceof MethodCallExpr factory)) {
                break;
            }
            if (MethodCalls.isStaticCallOn(factory, BINDABLE)) {
                return factoryTarget(factory);
            }
            if (!DECORATORS.contains(factory.getNameAsString()) || factory.getScope().isEmpty()) {
                break;
            }
            argument = LocalTypes.initialExpression(factory.getScope().get());
        }
        return LibraryTypes.declared(expression).filter(type -> LibraryTypes.isType(type, BINDABLE))
                .flatMap(type -> LibraryTypes.argument(type, 0)).filter(type -> !type.isWildcardType()).map(Target::value);
    }

    public static Optional<Target> factoryTarget(MethodCallExpr factory) {
        String name = factory.getNameAsString();
        if (name.equals("mapOf") && factory.getArguments().size() == 2) {
            return classType(factory.getArgument(1)).map(type -> new Target(type, Shape.MAP_VALUES));
        }
        if (factory.getArguments().size() != 1) {
            return Optional.empty();
        }
        Expression argument = factory.getArgument(0);
        return switch (name) {
            case "listOf", "setOf" -> classType(argument).map(type -> new Target(type, Shape.ELEMENTS));
            case "of" -> classType(argument).map(Target::value);
            case "ofInstance" -> instanceType(argument).map(Target::value);
            default -> Optional.empty();
        };
    }

    public static Optional<Type> classType(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        return value instanceof ClassExpr literal ? Optional.of(literal.getType()) : Optional.empty();
    }

    public static Optional<Type> instanceType(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        if (value instanceof ObjectCreationExpr created && !created.getType().isUsingDiamondOperator()) {
            return Optional.of(created.getType());
        }
        return LibraryTypes.declared(expression);
    }
}
