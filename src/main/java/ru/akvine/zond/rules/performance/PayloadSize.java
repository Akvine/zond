package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Set;

/** Единица оценки — три трети входного размера N, для Base64 нужны четыре. */
public enum PayloadSize {
    BINARY(3), BASE64(4), HEX(6), REFERENCES(3), BUFFER(3);

    private static final Set<String> STREAMS = Set.of("InputStream", "BufferedInputStream", "FileInputStream",
            "DataInputStream", "ServletInputStream", "ZipInputStream", "GZIPInputStream");
    private static final int SMALL_BYTES = 1_048_576;
    private static final int SMALL_ROWS = 1024;
    private final int thirds;

    private PayloadSize(int thirds) {
        this.thirds = thirds;
    }

    public int thirds() {
        return thirds;
    }

    public static boolean potential(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "readAllBytes", "readAllLines", "getBytes", "transferTo" -> true;
            default -> false;
        };
    }

    public static PayloadSize source(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        String operation = call.getNameAsString();
        int count = call.getArguments().size();
        if (operation.equals("readAllLines") && count >= 1 && LibrarySymbols.on(call, "java.nio.file.Files")) {
            return REFERENCES;
        }
        if (operation.equals("readAllBytes") && count == 1 && LibrarySymbols.on(call, "java.nio.file.Files")) {
            return BINARY;
        }
        if (receiver == null) {
            return null;
        }
        if (operation.equals("getBytes") && count == 0
                && LibraryTypes.isType(receiver, "org.springframework.web.multipart.MultipartFile")) {
            return BINARY;
        }
        if (operation.equals("readAllBytes") && count == 0 && stream(receiver)) {
            return BINARY;
        }
        if (operation.equals("transferTo") && count == 1 && stream(receiver)
                && LibraryTypes.isType(call.getArgument(0), "java.io.ByteArrayOutputStream")) {
            return BUFFER;
        }
        return null;
    }

    public static boolean stream(Expression input) {
        if (input instanceof MethodCallExpr call && call.getNameAsString().equals("getInputStream")
                && call.getScope().filter(scope -> LibraryTypes.isType(scope,
                        "org.springframework.web.multipart.MultipartFile")).isPresent()) {
            return true;
        }
        String type = LocalTypes.typeOf(input).orElse("");
        if (!STREAMS.contains(type)) {
            return false;
        }
        String namespace = switch (type) {
            case "ZipInputStream", "GZIPInputStream" -> "java.util.zip.";
            case "ServletInputStream" -> "jakarta.servlet.";
            default -> "java.io.";
        };
        return LibraryTypes.compatible(input, type, namespace + type)
                || type.equals("ServletInputStream") && LibraryTypes.compatible(input, type, "javax.servlet." + type);
    }

    public static boolean limited(Expression copy, MethodCallExpr origin) {
        return Guards.guardedByBranch(copy, (test, truth) -> {
            if (!(test instanceof BinaryExpr relation)) {
                return false;
            }
            boolean smaller = switch (relation.getOperator()) {
                case LESS, LESS_EQUALS -> truth;
                case GREATER, GREATER_EQUALS -> !truth;
                case EQUALS -> truth;
                case NOT_EQUALS -> !truth;
                default -> false;
            };
            Expression length = smaller ? relation.getLeft() : relation.getRight();
            Expression limit = smaller ? relation.getRight() : relation.getLeft();
            if ((relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS && truth)
                    || (relation.getOperator() == BinaryExpr.Operator.EQUALS && !truth)) {
                return false;
            }
            Expression value = LocalTypes.initialExpression(length);
            int maximum = SMALL_BYTES;
            if (value instanceof FieldAccessExpr field && field.getNameAsString().equals("length")) {
                if (LocalTypes.initialExpression(field.getScope()) != origin) {
                    return false;
                }
            } else if (value instanceof MethodCallExpr call) {
                if (call.getNameAsString().equals("size") && call.getArguments().isEmpty()
                        && call.getScope().map(LocalTypes::initialExpression).orElse(null) == origin) {
                    maximum = SMALL_ROWS;
                } else if (!inputSize(call, origin)) {
                    return false;
                }
            } else {
                return false;
            }
            Object constant = ConstantValues.evaluate(limit).orElse(null);
            return constant instanceof Number number && number.doubleValue() >= 0 && number.doubleValue() <= maximum;
        });
    }

    public static boolean inputSize(MethodCallExpr size, MethodCallExpr origin) {
        if (size.getNameAsString().equals("size") && size.getArguments().size() == 1
                && !origin.getArguments().isEmpty() && LibrarySymbols.on(size, "java.nio.file.Files")
                && LibrarySymbols.on(origin, "java.nio.file.Files")) {
            return same(size.getArgument(0), origin.getArgument(0));
        }
        return size.getNameAsString().equals("getSize") && origin.getNameAsString().equals("getBytes")
                && size.getScope().isPresent() && origin.getScope().isPresent()
                && same(size.getScope().get(), origin.getScope().get());
    }

    public static boolean same(Expression first, Expression second) {
        Node key = LocalTypes.aliasRoot(first).orElse(null);
        return key != null && !ConstantValues.isReassigned(key) && key == LocalTypes.aliasRoot(second).orElse(null);
    }
}
