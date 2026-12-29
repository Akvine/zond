package ru.akvine.zond.rules.support.identifiers;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Вход поиска и извлекаемое из объекта значение. Сравнение двух произвольных полей не задаёт направление. */
public record IdentifierLookup(Node origin, IdentifierName expected, String kind, IdentifierAccess access,
                               boolean explicitContract, TypeDeclaration<?> indexedType) {
    private static final Set<String> SCALARS = Set.of("UUID", "Long", "Integer", "String", "BigInteger");

    public enum Operation {
        MEMBERSHIP, KEY, EQUALITY
    }

    public static IdentifierLookup of(MethodCallExpr call, IdentifierMembers members) {
        Expression receiver = call.getScope().orElse(null);
        int size = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "contains" -> size == 1 ? lookup(receiver, call.getArgument(0), Operation.MEMBERSHIP, members) : null;
            case "containsKey", "get", "remove" -> size == 1 ? lookup(receiver, call.getArgument(0), Operation.KEY, members) : null;
            case "getOrDefault" -> size == 2 ? lookup(receiver, call.getArgument(0), Operation.KEY, members) : null;
            case "equals" -> equality(call, receiver, members);
            default -> null;
        };
    }

    public static IdentifierLookup equality(MethodCallExpr call, Expression receiver, IdentifierMembers members) {
        Expression left;
        Expression right;
        if (call.getArguments().size() == 1 && receiver != null) {
            left = receiver;
            right = call.getArgument(0);
        } else if (call.getArguments().size() == 2 && LibrarySymbols.on(call, "java.util.Objects")) {
            left = call.getArgument(0);
            right = call.getArgument(1);
        } else {
            return null;
        }
        IdentifierLookup first = lookup(left, right, Operation.EQUALITY, members);
        return first != null ? first : lookup(right, left, Operation.EQUALITY, members);
    }

    public static IdentifierLookup lookup(Expression receiver, Expression argument, Operation operation,
                                          IdentifierMembers members) {
        if (receiver == null || !reference(Nodes.unwrap(receiver))) {
            return null;
        }
        IdentifierAccess access = IdentifierAccess.read(argument);
        if (access == null) {
            return null;
        }
        Expression base = LocalTypes.aliasReference(receiver);
        Node origin = LocalTypes.findDeclaration(base).orElse(null);
        String name;
        Type type;
        if (origin instanceof Parameter parameter && !parameter.isVarArgs()) {
            name = parameter.getNameAsString();
            type = parameter.getType();
        } else if (origin instanceof VariableDeclarator variable) {
            name = variable.getNameAsString();
            type = variable.getType();
        } else {
            return null;
        }
        if (ConstantValues.isReassigned(origin)) {
            return null;
        }
        Type key = operation == Operation.EQUALITY ? type : LibraryTypes.argument(type, 0).orElse(null);
        String kind = kind(key);
        if (kind.isEmpty() || operation == Operation.KEY && !LinearSources.isMap(base)
                || operation == Operation.MEMBERSHIP && !LinearSources.isCollection(base)) {
            return null;
        }
        if (operation != Operation.EQUALITY && origin instanceof VariableDeclarator local
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
            IdentifierProjection projection = IdentifierWrites.before(local, argument, operation == Operation.KEY, members);
            if (projection == null) {
                return null;
            }
            return new IdentifierLookup(projection.site(), projection.name(), kind, access, true, projection.owner());
        }
        IdentifierName expected = expected(name, operation);
        if (expected == null || !expected.distinct(access.name())) {
            return null;
        }
        boolean contract = Nodes.enclosingCallable(argument).filter(MethodDeclaration.class::isInstance)
                .map(MethodDeclaration.class::cast).map(method -> expected.mentionedIn(method.getNameAsString())).orElse(false);
        if (operation == Operation.EQUALITY && (!contract || !(origin instanceof Parameter))) {
            return null;
        }
        return new IdentifierLookup(origin, expected, kind, access, contract, null);
    }

    public static IdentifierName expected(String name, Operation operation) {
        return switch (operation) {
            case KEY -> IdentifierName.key(name).orElse(null);
            case MEMBERSHIP -> name.endsWith("s")
                    ? IdentifierName.of(name.substring(0, name.length() - 1)).orElse(null) : null;
            case EQUALITY -> IdentifierName.of(name).orElse(null);
        };
    }

    public static boolean reference(Expression receiver) {
        return receiver.isNameExpr() || receiver.isFieldAccessExpr() && receiver.asFieldAccessExpr().getScope().isThisExpr();
    }

    public static String kind(Type type) {
        if (type == null) {
            return "";
        }
        String name = LocalTypes.typeName(type);
        if (name.equals("long") || name.equals("int")) {
            return name.equals("long") ? "Long" : "Integer";
        }
        if (!SCALARS.contains(name)) {
            return "";
        }
        String qualified = switch (name) {
            case "UUID" -> "java.util.UUID";
            case "BigInteger" -> "java.math.BigInteger";
            default -> "java.lang." + name;
        };
        return LibraryTypes.compatible(type, qualified) ? name : "";
    }
}
