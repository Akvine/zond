package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Map;
import java.util.Set;

/** Равенство ключей после упаковки в объект. Не исполняет equals, hashCode или toString анализируемого кода. */
public final class KeyConstants {
    private static final int LIMIT = 12;
    private static final Map<String, String> BOXES = Map.of("Integer", "int", "Byte", "byte", "Short", "short",
            "Long", "long", "Float", "float", "Double", "double", "Character", "char");
    private static final Set<String> JAVA_LANG = Set.of("Object", "String", "Boolean", "Character", "Integer",
            "Byte", "Short", "Long", "Float", "Double", "Void", "StringBuilder", "Class", "Number", "CharSequence");

    /** Повтор одной ссылки доказывает совпадение. Две разные ссылки ещё не доказывают различие. */
    public record Reference(Node declaration) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Reference reference && declaration == reference.declaration();
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(declaration);
        }
    }

    public record EnumValue(Reference owner, String name) {
    }

    private KeyConstants() {
    }

    public static Object value(Expression input) {
        return value(input, 0);
    }

    public static Object value(Expression input, int depth) {
        if (depth >= LIMIT) {
            return null;
        }
        Expression current = Nodes.unwrap(input);
        Object result = ConstantEvaluator.unbound().value(current).orElse(null);
        if (result != null) {
            return result;
        }
        if (current.isCastExpr() && current.asCastExpr().getType().isReferenceType()) {
            return value(current.asCastExpr().getExpression(), depth + 1);
        }
        if (current instanceof MethodCallExpr call) {
            return factory(call, depth);
        }
        if (current instanceof ObjectCreationExpr created && created.getArguments().size() == 1
                && LibraryTypes.isType(created.getType(), "java.lang.String")) {
            Object text = value(created.getArgument(0), depth + 1);
            return text instanceof String ? text : null;
        }
        ErasedParameter token = ReflectionSignature.classToken(current);
        if (token != null) {
            if (token.qualified().isEmpty() && JAVA_LANG.contains(token.name())
                    && LibraryTypes.imported(current, "java.lang." + token.name(), token.name())) {
                return new ErasedParameter(token.name(), "java.lang." + token.name(), token.dimensions());
            }
            return token;
        }
        if (current instanceof FieldAccessExpr field) {
            Object constant = namedConstant(field);
            if (constant != null) {
                return constant;
            }
        }
        if (!current.isNameExpr() && !current.isFieldAccessExpr()) {
            return null;
        }
        VariableDeclarator variable = ConstantDeclarations.variable(current).orElse(null);
        if (variable != null && ConstantDeclarations.stable(variable)) {
            Object initial = variable.getInitializer().map(v -> value(v, depth + 1)).orElse(null);
            if (initial != null) {
                return initial;
            }
            if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isStatic()
                    && current.isFieldAccessExpr() && !current.asFieldAccessExpr().getScope().isThisExpr()) {
                return null;
            }
            return new Reference(variable);
        }
        Node declared = LocalTypes.findDeclaration(current).orElse(null);
        return declared instanceof Parameter && !ConstantValues.isReassigned(declared) ? new Reference(declared) : null;
    }

    public static Object namedConstant(FieldAccessExpr field) {
        String name = field.getNameAsString();
        if ((name.equals("TRUE") || name.equals("FALSE")) && LibrarySymbols.constantOwner(field, "java.lang.Boolean")) {
            return name.equals("TRUE");
        }
        Expression scope = field.getScope();
        if (!scope.isNameExpr() && !scope.isFieldAccessExpr() || LocalTypes.findDeclaration(scope).isPresent()) {
            return null;
        }
        TypeDeclaration<?> declaration = ProjectDeclarations.of(field).find(Nodes.text(scope), field).orElse(null);
        if (declaration instanceof EnumDeclaration enumeration && enumeration.getEntries().stream()
                .anyMatch(entry -> entry.getNameAsString().equals(name))) {
            return new EnumValue(new Reference(enumeration), name);
        }
        return null;
    }

    public static Object factory(MethodCallExpr call, int depth) {
        if (!call.getNameAsString().equals("valueOf") || call.getArguments().size() != 1) {
            return null;
        }
        Object argument = value(call.getArgument(0), depth + 1);
        if (argument instanceof Boolean && LibrarySymbols.on(call, "java.lang.Boolean")) {
            return argument;
        }
        if (argument == null || argument instanceof Reference || argument instanceof EnumValue
                || argument instanceof ErasedParameter) {
            return null;
        }
        if (LibrarySymbols.on(call, "java.lang.String")) {
            return String.valueOf(argument);
        }
        if (ConstantArithmetic.numeric(argument)) {
            for (Map.Entry<String, String> box : BOXES.entrySet()) {
                if (LibrarySymbols.on(call, "java.lang." + box.getKey())) {
                    return ConstantArithmetic.convert(box.getValue(), argument);
                }
            }
        }
        return null;
    }
}
