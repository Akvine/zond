package ru.akvine.zond.rules.support.events;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Вызов допустим для каждого класса из списка событий. Неизвестный библиотечный тип не считаем ошибкой. */
public final class ListenerEventTypes {
    private static final Set<String> FINAL_VALUES = Set.of("String", "Boolean", "Character", "Long", "Integer",
            "Double", "Float", "Short", "Byte", "UUID", "LocalDate", "LocalDateTime", "Instant");

    private ListenerEventTypes() {
    }

    public static boolean conflicting(AnnotationExpr listener, ProjectClasses classes) {
        List<Expression> values = AnnotationValues.expressions(listener, Set.of("value"));
        List<Expression> types = AnnotationValues.expressions(listener, Set.of("classes"));
        if (values.isEmpty() || types.isEmpty()) {
            return false;
        }
        if (values.size() != types.size()) {
            return true;
        }
        for (int index = 0; index < values.size(); index++) {
            if (!(values.get(index) instanceof ClassExpr value) || !(types.get(index) instanceof ClassExpr type)) {
                continue;
            }
            if (!LocalTypes.typeName(value.getType()).equals(LocalTypes.typeName(type.getType()))) {
                return true;
            }
            Optional<TypeDeclaration<?>> left = value.getType().toClassOrInterfaceType().flatMap(classes::resolveType);
            Optional<TypeDeclaration<?>> right = type.getType().toClassOrInterfaceType().flatMap(classes::resolveType);
            if (left.isPresent() && right.isPresent() && left.get() != right.get()) {
                return true;
            }
        }
        return false;
    }

    public static Optional<String> incompatible(MethodDeclaration method, List<Expression> declared,
                                                ProjectClasses classes) {
        if (method.getParameters().size() != 1 || declared.isEmpty()) {
            return Optional.empty();
        }
        Type argument = method.getParameter(0).getType();
        if (!argument.isClassOrInterfaceType() || method.getParameter(0).isVarArgs()) {
            return Optional.empty();
        }
        for (Expression expression : declared) {
            if (expression instanceof ClassExpr event && event.getType().isClassOrInterfaceType()
                    && disjoint(event.getType().asClassOrInterfaceType(), argument.asClassOrInterfaceType(), classes)) {
                return Optional.of(event.getType().asString());
            }
        }
        return Optional.empty();
    }

    private static boolean disjoint(ClassOrInterfaceType event, ClassOrInterfaceType argument, ProjectClasses classes) {
        if (event.getNameAsString().equals(argument.getNameAsString()) || "Object".equals(argument.getNameAsString())) {
            return false;
        }
        Optional<TypeDeclaration<?>> actual = classes.resolveType(event);
        Optional<TypeDeclaration<?>> expected = classes.resolveType(argument);
        if (actual.isEmpty() || expected.isEmpty()) {
            return actual.isEmpty() && expected.isEmpty() && FINAL_VALUES.contains(event.getNameAsString())
                    && FINAL_VALUES.contains(argument.getNameAsString());
        }
        if (actual.get().isRecordDeclaration() && expected.get().isRecordDeclaration()) {
            return actual.get() != expected.get();
        }
        if (!(actual.get() instanceof ClassOrInterfaceDeclaration source)
                || !(expected.get() instanceof ClassOrInterfaceDeclaration target)
                || source.isInterface() || target.isInterface() || source.isAbstract() || source == target) {
            return false;
        }
        Set<ClassOrInterfaceDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ClassOrInterfaceDeclaration current = source;
        while (seen.add(current)) {
            if (current == target) {
                return false;
            }
            if (current.getExtendedTypes().isEmpty()) {
                return true;
            }
            Optional<ClassOrInterfaceDeclaration> parent = classes.parent(current);
            if (parent.isEmpty()) {
                return false;
            }
            current = parent.get();
        }
        return false;
    }
}
