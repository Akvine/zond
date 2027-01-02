package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.resolution.types.ResolvedWildcard;

import java.util.List;

/** Сигнатура для выбора перегрузки. Неизвестные части и переменные типа не объединяются. */
public final class CallParameterTypes {
    private static final int MAX_DEPTH = 5;
    private static final int MAX_ARGUMENTS = 3;
    private static final int MAX_SIGNATURE = 512;

    private CallParameterTypes() {
    }

    public static String of(MethodCallExpr call) {
        try {
            List<Expression> args = call.getArguments();
            if (args.isEmpty()) {
                return "";
            }
            String first = argument(args.get(0), args.size() == 1 && call.getScope().isEmpty());
            if (first == null || args.size() == 1) {
                return first;
            }
            String second = argument(args.get(1));
            return second == null || args.size() != 2 ? null : first + ";" + second;
        } catch (RuntimeException | StackOverflowError unavailable) {
            return null;
        }
    }

    public static String argument(Expression input) {
        return argument(input, false);
    }

    // В одиночном аргументе нет зависимостей между захватами ? у разных параметров.
    private static String argument(Expression input, boolean singleImport) {
        Expression value = Nodes.unwrap(input);
        if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()) {
            return "java.lang.String";
        }
        if (value.isIntegerLiteralExpr()) {
            return "int";
        }
        if (value.isLongLiteralExpr()) {
            return "long";
        }
        if (value.isCharLiteralExpr()) {
            return "char";
        }
        if (value.isBooleanLiteralExpr()) {
            return "boolean";
        }
        if (value instanceof MethodCallExpr call) {
            // Выбор generic-перегрузки у JavaParser и уточнённый тип могут расходиться.
            // Не переносим подстановку такого вложенного вызова в другие выражения.
            return DeclaredResults.known(call) == null ? concrete(StaticOverloads.result(call), 0, singleImport) : null;
        }
        if (value.isNameExpr() || value.isFieldAccessExpr() || value.isArrayAccessExpr() || fixedType(value)) {
            return concrete(value.calculateResolvedType(), 0, singleImport);
        }
        return null;
    }

    public static boolean fixedType(Expression value) {
        if (value.isObjectCreationExpr()) {
            return value.asObjectCreationExpr().getAnonymousClassBody().isEmpty()
                    && !value.asObjectCreationExpr().getType().isUsingDiamondOperator();
        }
        return value.isClassExpr() || value.isCastExpr() || value.isDoubleLiteralExpr();
    }

    /** У получателя допускаем один уровень wildcard с известной границей. */
    public static String receiver(Expression value) {
        if (value instanceof MethodCallExpr call) {
            return concrete(StaticOverloads.result(call), 0, true);
        }
        return argument(value);
    }

    public static String concrete(ResolvedType value, int depth) {
        return concrete(value, depth, false);
    }

    public static String concrete(ResolvedType value, int depth, boolean allowWildcard) {
        if (depth >= MAX_DEPTH) {
            return null;
        }
        if (value.isPrimitive()) {
            return value.describe();
        }
        if (value.isArray()) {
            String component = concrete(value.asArrayType().getComponentType(), depth + 1);
            return component == null ? null : component + "[]";
        }
        if (!value.isReferenceType()) {
            return null;
        }
        ResolvedReferenceType reference = value.asReferenceType();
        ResolvedReferenceTypeDeclaration type = reference.getTypeDeclaration().orElse(null);
        if (type == null) {
            return null;
        }
        Node source = type.toAst().orElse(null);
        if (source != null && (!(source instanceof TypeDeclaration<?> declaration)
                || declaration.getFullyQualifiedName().isEmpty())) {
            return null;
        }
        String name = reference.getQualifiedName();
        List<ResolvedType> arguments = reference.typeParametersValues();
        if (arguments.isEmpty()) {
            return name;
        }
        if (arguments.size() > MAX_ARGUMENTS) {
            return null;
        }
        StringBuilder key = new StringBuilder(name).append('<');
        for (ResolvedType parameter : arguments) {
            String item;
            if (allowWildcard && parameter instanceof ResolvedWildcard wildcard) {
                if (!wildcard.isBounded()) {
                    item = "?";
                } else {
                    String bound = concrete(wildcard.getBoundedType(), depth + 1);
                    item = bound == null ? null : (wildcard.isExtends() ? "?+" : "?-") + bound;
                }
            } else {
                item = concrete(parameter, depth + 1);
            }
            if (item == null || key.length() + item.length() > MAX_SIGNATURE) {
                return null;
            }
            key.append(item).append(',');
        }
        return key.append('>').toString();
    }
}
