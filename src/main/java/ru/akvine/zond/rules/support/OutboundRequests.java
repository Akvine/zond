package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Уточняет запасной поиск DTO по имени в клиентских библиотеках без контроллеров. */
public final class OutboundRequests {
    private static final Set<String> SERIALIZERS = Set.of("writeValueAsString", "writeValueAsBytes", "toJson");

    private OutboundRequests() {
    }

    public static Set<ClassOrInterfaceDeclaration> find(List<SourceFile> files, ProjectClasses classes) {
        Set<ClassOrInterfaceDeclaration> created = identitySet();
        Set<ClassOrInterfaceDeclaration> serialized = identitySet();
        Set<ClassOrInterfaceDeclaration> incoming = identitySet();
        for (SourceFile file : files) {
            for (ObjectCreationExpr creation : file.nodesOf(ObjectCreationExpr.class)) {
                if (!TestClasses.isInside(creation)) {
                    classes.resolve(creation.getType()).ifPresent(created::add);
                }
            }
            // Публичный контракт или явная передача типа десериализатору оставляет направление открытым.
            for (ClassExpr literal : file.nodesOf(ClassExpr.class)) {
                collect(literal.getType(), classes, incoming);
            }
            for (Parameter parameter : file.nodesOf(Parameter.class)) {
                if (parameter.getParentNode().filter(MethodDeclaration.class::isInstance)
                        .map(MethodDeclaration.class::cast).filter(MethodDeclaration::isPrivate).isEmpty()) {
                    collect(parameter.getType(), classes, incoming);
                }
            }
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (SERIALIZERS.contains(call.getNameAsString()) && call.getArguments().size() == 1
                        && !TestClasses.isInside(call)) {
                    LocalTypes.findDeclaration(call.getArgument(0)).ifPresent(declaration -> {
                        if (declaration instanceof Parameter parameter) {
                            collect(parameter.getType(), classes, serialized);
                        } else if (declaration instanceof VariableDeclarator variable) {
                            collect(variable.getType(), classes, serialized);
                        }
                    });
                }
            }
        }
        created.retainAll(serialized);
        created.removeAll(incoming);
        return created;
    }

    private static void collect(Type type, ProjectClasses classes, Set<ClassOrInterfaceDeclaration> result) {
        if (type.isArrayType()) {
            collect(type.asArrayType().getComponentType(), classes, result);
        } else if (type.isClassOrInterfaceType()) {
            classes.resolve(type.asClassOrInterfaceType()).ifPresent(result::add);
            type.asClassOrInterfaceType().getTypeArguments()
                    .ifPresent(arguments -> arguments.forEach(argument -> collect(argument, classes, result)));
        }
    }

    private static Set<ClassOrInterfaceDeclaration> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
