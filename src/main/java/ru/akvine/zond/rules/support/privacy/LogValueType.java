package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Тип вместе с привязками параметров, чтобы List<Long> и List<String> давали разные ответы. */
public record LogValueType(Type type, Map<String, LogValueType> bindings) {
    private static final int MAX_DEPTH = 10;
    private static final Set<String> FIRST = Set.of("get", "getFirst", "getLast", "element", "peek", "orElseThrow");
    public static final LogValueType UNKNOWN = new LogValueType(null, Map.of());

    public static LogValueType of(Expression input, int depth) {
        if (depth >= MAX_DEPTH) {
            return UNKNOWN;
        }
        Expression value = Nodes.unwrap(input);
        if (value instanceof FieldAccessExpr field) {
            return of(field.getScope(), depth + 1).field(field.getNameAsString());
        }
        if (value instanceof MethodCallExpr call && call.getScope().isPresent()) {
            LogValueType owner = of(call.getScope().get(), depth + 1);
            String name = call.getNameAsString();
            if (owner.type instanceof ClassOrInterfaceType named && FIRST.contains(name)) {
                RenderShape.Kind kind = RenderShapes.writtenContainer(named);
                if (kind == RenderShape.Kind.MAP && name.equals("get")) {
                    return owner.argument(1);
                }
                if (kind == RenderShape.Kind.ELEMENTS || kind == RenderShape.Kind.OPTIONAL) {
                    return owner.argument(0);
                }
            }
            if (call.getArguments().isEmpty()) {
                MethodDeclaration method = owner.method(name);
                if (method != null) {
                    return owner.member(method.getType());
                }
                return owner.field(PropertyAccess.readProperty(name).orElse(name));
            }
        }
        if (value.isArrayAccessExpr()) {
            LogValueType array = of(value.asArrayAccessExpr().getName(), depth + 1);
            if (array.type != null && array.type.isArrayType()) {
                return array.resolve(array.type.asArrayType().getComponentType());
            }
        }
        Type written = value.isObjectCreationExpr() ? value.asObjectCreationExpr().getType()
                : value.isCastExpr() ? value.asCastExpr().getType() : LibraryTypes.declared(value).orElse(null);
        return written == null ? UNKNOWN : new LogValueType(written, Map.of());
    }

    public TypeDeclaration<?> declaration() {
        if (!(type instanceof ClassOrInterfaceType named)) {
            return null;
        }
        return ProjectDeclarations.of(type).find(named.getNameWithScope(), type).orElse(null);
    }

    public LogValueType resolve(Type target) {
        if (target instanceof ClassOrInterfaceType named && bindings.containsKey(named.getNameWithScope())) {
            return bindings.get(named.getNameWithScope());
        }
        return new LogValueType(target, bindings);
    }

    public LogValueType argument(int index) {
        return LibraryTypes.argument(type, index).map(this::resolve).orElse(UNKNOWN);
    }

    public Map<String, LogValueType> parameters() {
        if (!(declaration() instanceof NodeWithTypeParameters<?> owner)
                || !(type instanceof ClassOrInterfaceType named) || named.getTypeArguments().isEmpty()) {
            return Map.of();
        }
        List<TypeParameter> parameters = owner.getTypeParameters();
        if (parameters.size() != named.getTypeArguments().get().size()) {
            return Map.of();
        }
        Map<String, LogValueType> result = new HashMap<>(parameters.size());
        for (int i = 0; i < parameters.size(); i++) {
            result.put(parameters.get(i).getNameAsString(), argument(i));
        }
        return result;
    }

    public LogValueType member(Type target) {
        Map<String, LogValueType> arguments = parameters();
        if (target instanceof ClassOrInterfaceType named && arguments.containsKey(named.getNameWithScope())) {
            return arguments.get(named.getNameWithScope());
        }
        return new LogValueType(target, arguments);
    }

    public LogValueType parent() {
        if (declaration() instanceof ClassOrInterfaceDeclaration owner && owner.getExtendedTypes().size() == 1) {
            return member(owner.getExtendedTypes().get(0));
        }
        return UNKNOWN;
    }

    public LogValueType field(String name) {
        TypeDeclaration<?> owner = declaration();
        if (owner == null) {
            return UNKNOWN;
        }
        if (owner instanceof RecordDeclaration record) {
            for (Parameter component : record.getParameters()) {
                if (component.getNameAsString().equals(name)) {
                    return member(component.getType());
                }
            }
        }
        return DeclaredMembers.of(owner).field(name).map(VariableDeclarator::getType).map(this::member).orElse(UNKNOWN);
    }

    public MethodDeclaration method(String name) {
        TypeDeclaration<?> owner = declaration();
        if (owner == null) {
            return null;
        }
        Optional<MethodDeclaration> candidate = DeclaredMembers.of(owner).methods(name).stream()
                .filter(method -> !method.isStatic() && method.getParameters().isEmpty()).findFirst();
        return candidate.orElse(null);
    }
}
