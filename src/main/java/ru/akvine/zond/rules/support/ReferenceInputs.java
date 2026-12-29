package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Фактические входные параметры ссылки на метод, например String у Consumer&lt;String&gt;. */
public record ReferenceInputs(List<ErasedParameter> types) {
    private static final Set<String> SAME = Set.of("BinaryOperator", "Comparator");
    private static final Set<String> PRIMITIVES = Set.of("Int", "Long", "Double");

    public static ReferenceInputs of(MethodReferenceExpr reference) {
        Node part = reference;
        while (part.getParentNode().isPresent()) {
            Node parent = part.getParentNode().orElseThrow();
            if (parent instanceof EnclosedExpr || parent instanceof ConditionalExpr) {
                part = parent;
                continue;
            }
            if (parent instanceof CastExpr cast) {
                return from(cast.getType());
            }
            if (parent instanceof VariableDeclarator variable) {
                return from(variable.getType());
            }
            if (parent instanceof AssignExpr assignment && assignment.getValue() == part) {
                return from(LibraryTypes.declared(assignment.getTarget()).orElse(null));
            }
            if (parent instanceof ReturnStmt) {
                return returnedBy(parent);
            }
            if (parent instanceof MethodCallExpr call) {
                return argument(call, part);
            }
            break;
        }
        return null;
    }

    public static ReferenceInputs returnedBy(Node statement) {
        for (Node owner = statement; owner != null; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof MethodDeclaration method) {
                return from(method.getType());
            }
            if (owner instanceof LambdaExpr || owner instanceof TypeDeclaration<?>) {
                break;
            }
        }
        return null;
    }

    public static ReferenceInputs argument(MethodCallExpr call, Node part) {
        for (int position = 0; position < call.getArguments().size(); position++) {
            if (call.getArgument(position) != part) {
                continue;
            }
            MethodDeclaration callee = Types.declaration(call).orElse(null);
            if (callee == null && (call.getScope().isEmpty() || call.getScope().filter(Expression::isThisExpr).isPresent())) {
                callee = call.findAncestor(ClassOrInterfaceDeclaration.class)
                        .flatMap(owner -> MethodCalls.findCallee(call, owner)).orElse(null);
            }
            if (callee != null) {
                return position < callee.getParameters().size() ? from(callee.getParameter(position).getType()) : null;
            }
            if (position == 0) {
                return elements(call);
            }
        }
        return null;
    }

    public static ReferenceInputs elements(MethodCallExpr call) {
        Type one = ElementTypes.callbackParameter(call, 0, 1).orElse(null);
        if (one != null) {
            return new ReferenceInputs(List.of(ErasedParameter.of(one, false)));
        }
        ErasedParameter scalar = PrimitiveStreamElements.input(call);
        if (scalar != null) {
            return new ReferenceInputs(List.of(scalar));
        }
        Type left = ElementTypes.callbackParameter(call, 0, 2).orElse(null);
        Type right = ElementTypes.callbackParameter(call, 1, 2).orElse(null);
        return left == null || right == null ? null : new ReferenceInputs(List.of(
                ErasedParameter.of(left, false), ErasedParameter.of(right, false)));
    }

    public static ReferenceInputs from(Type type) {
        if (!(type instanceof ClassOrInterfaceType named)) {
            return null;
        }
        TypeDeclaration<?> declaration = ProjectDeclarations.of(named).find(named.getNameWithScope(), named).orElse(null);
        if (declaration instanceof ClassOrInterfaceDeclaration owner) {
            return declared(owner, named);
        }
        LambdaArguments.Contract contract = LambdaArguments.contract(named);
        if (contract == null) {
            return null;
        }
        List<ErasedParameter> types = new ArrayList<>(contract.arity());
        for (int i = 0; i < contract.arity(); i++) {
            ErasedParameter value = standardParameter(named, i);
            if (value == null) {
                return null;
            }
            types.add(value);
        }
        return new ReferenceInputs(List.copyOf(types));
    }

    public static ErasedParameter standardParameter(ClassOrInterfaceType type, int position) {
        String name = type.getNameAsString();
        for (String primitive : PRIMITIVES) {
            if (name.startsWith(primitive) || position == 1 && name.startsWith("Obj" + primitive)) {
                return new ErasedParameter(primitive.toLowerCase(java.util.Locale.ROOT), "", 0);
            }
        }
        Type value = LibraryTypes.argument(type, SAME.contains(name) ? 0 : position).orElse(null);
        return concrete(value) ? ErasedParameter.of(value, false) : null;
    }

    public static boolean concrete(Type type) {
        return type != null && !type.isWildcardType() && !ElementTypes.isTypeVariable(type.getElementType());
    }

    public static ReferenceInputs declared(ClassOrInterfaceDeclaration owner, ClassOrInterfaceType target) {
        MethodDeclaration method = LambdaArguments.abstractMethod(owner);
        if (method == null) {
            return null;
        }
        List<ErasedParameter> types = new ArrayList<>(method.getParameters().size());
        for (Parameter parameter : method.getParameters()) {
            Type value = parameter.getType();
            if (ElementTypes.isTypeVariable(value) && method.getTypeParameters().isEmpty()) {
                for (int i = 0; i < owner.getTypeParameters().size(); i++) {
                    if (owner.getTypeParameter(i).getNameAsString().equals(value.asString())) {
                        value = LibraryTypes.argument(target, i).orElse(null);
                        break;
                    }
                }
            }
            if (!concrete(value)) {
                return null;
            }
            types.add(ErasedParameter.of(value, parameter.isVarArgs()));
        }
        return new ReferenceInputs(List.copyOf(types));
    }
}
