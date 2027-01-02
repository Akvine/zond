package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.WildcardType;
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

    public static Set<TypeDeclaration<?>> find(List<SourceFile> files, ProjectClasses classes) {
        Set<TypeDeclaration<?>> created = identitySet();
        Set<TypeDeclaration<?>> serialized = identitySet();
        Set<TypeDeclaration<?>> incoming = identitySet();
        Set<TypeDeclaration<?>> clients = identitySet();
        for (SourceFile file : files) {
            for (ClassOrInterfaceDeclaration owner : file.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (owner.isInterface() && Handlers.isClient(owner) && !TestClasses.isInside(owner)) {
                    clients.add(owner);
                }
            }
            for (ObjectCreationExpr creation : file.nodesOf(ObjectCreationExpr.class)) {
                if (!TestClasses.isInside(creation)) {
                    classes.resolveType(creation.getType()).ifPresent(created::add);
                }
            }
            // Публичный контракт или явная передача типа десериализатору оставляет направление открытым.
            for (ClassExpr literal : file.nodesOf(ClassExpr.class)) {
                collectInput(literal.getType(), classes, incoming);
            }
            for (Parameter parameter : file.nodesOf(Parameter.class)) {
                if (parameter.getParentNode().orElse(null) instanceof MethodDeclaration method) {
                    if (method.isPrivate()) {
                        continue;
                    }
                    if (requestBody(parameter, method, clients)) {
                        collect(parameter.getType(), classes, serialized);
                        continue;
                    }
                }
                collectInput(parameter.getType(), classes, incoming);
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

    /** Проверяем только явно заданное тело удалённого вызова. У default-метода может быть своя семантика. */
    public static boolean requestBody(Parameter parameter, MethodDeclaration method, Set<TypeDeclaration<?>> clients) {
        return method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                && clients.contains(owner) && HttpEndpoints.remote(owner, method)
                && (Annotations.has(parameter, "RequestBody") || Annotations.has(parameter, "Body"));
    }

    public static void collectInput(Type type, ProjectClasses classes, Set<TypeDeclaration<?>> incoming) {
        collect(type, classes, incoming);
        // Публичный List<? extends Request> допускает внешние экземпляры.
        // По одной границе исходящего параметра фактический тип отправляемого объекта неизвестен.
        if (type.isArrayType() || type.isClassOrInterfaceType()
                && type.asClassOrInterfaceType().getTypeArguments().isPresent()) {
            type.walk(WildcardType.class, bound -> {
                bound.getExtendedType().ifPresent(upper -> collect(upper, classes, incoming));
                bound.getSuperType().ifPresent(lower -> collect(lower, classes, incoming));
            });
        }
    }

    private static void collect(Type type, ProjectClasses classes, Set<TypeDeclaration<?>> result) {
        if (type.isArrayType()) {
            collect(type.asArrayType().getComponentType(), classes, result);
        } else if (type.isClassOrInterfaceType()) {
            classes.resolveType(type.asClassOrInterfaceType()).ifPresent(result::add);
            type.asClassOrInterfaceType().getTypeArguments()
                    .ifPresent(arguments -> arguments.forEach(argument -> collect(argument, classes, result)));
        }
    }

    private static Set<TypeDeclaration<?>> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
