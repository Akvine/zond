package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Номер страницы, число строк на странице и уже вычисленное смещение имеют разную размерность. */
public enum PageRole {
    UNKNOWN, NUMBER, SIZE, OFFSET;

    private static final Set<String> NUMBERS = Set.of("page", "pages", "pagenumber", "pageindex", "pageno", "pageidx",
            "pagenum", "currentpage", "requestedpage", "number", "currentpagenumber", "currentpageindex");
    private static final Set<String> SIZES = Set.of("pagesize", "size", "pagelimit", "pagelength", "perpage",
            "itemsperpage", "rowsperpage", "recordsperpage", "maxresults", "limit", "count", "requestedsize");
    private static final Set<String> PAGE_TYPES = Set.of("Page", "Pageable", "PageRequest", "PageImpl", "Slice", "SliceImpl");

    public static PageRole named(String name) {
        String normalized = name.toLowerCase(Locale.ROOT).replace("_", "");
        if (NUMBERS.contains(normalized)) {
            return NUMBER;
        }
        return SIZES.contains(normalized) ? SIZE : UNKNOWN;
    }

    public static boolean libraryPage(Expression receiver) {
        String type = LocalTypes.typeOf(receiver).orElse("");
        if (PAGE_TYPES.contains(type)) {
            return LibraryTypes.compatible(receiver, type, "org.springframework.data.domain." + type);
        }
        return receiver instanceof MethodCallExpr call && (PageRequestCall.of(call) != null
                || call.getNameAsString().equals("getPageable") && call.getArguments().isEmpty()
                && call.getScope().flatMap(LocalTypes::typeOf).filter(PAGE_TYPES::contains).isPresent());
    }

    public static PageRole resolve(Expression input, Map<Node, Expression> arguments, int depth) {
        if (depth >= 14) {
            return UNKNOWN;
        }
        Expression value = LocalTypes.initialExpression(input);
        if (value.isCastExpr()) {
            return resolve(value.asCastExpr().getExpression(), arguments, depth + 1);
        }
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.PLUS) {
            return resolve(unary.getExpression(), arguments, depth + 1);
        }
        if (value instanceof NameExpr name) {
            Node variable = LocalTypes.findDeclaration(name).orElse(null);
            if (variable != null && arguments.containsKey(variable) && !ConstantValues.isReassigned(variable)) {
                PageRole actual = resolve(arguments.get(variable), arguments, depth + 1);
                if (actual != UNKNOWN) {
                    return actual;
                }
            }
            return named(name.getNameAsString());
        }
        if (value instanceof FieldAccessExpr field) {
            return named(field.getNameAsString());
        }
        if (value instanceof BinaryExpr binary) {
            return combine(binary.getOperator(), binary.getLeft(), binary.getRight(), arguments, depth + 1);
        }
        if (!(value instanceof MethodCallExpr call)) {
            return UNKNOWN;
        }
        String name = call.getNameAsString();
        if (call.getArguments().isEmpty() && call.getScope().isPresent()) {
            Expression receiver = call.getScope().get();
            if (name.equals("getOffset") && libraryPage(receiver)) {
                return OFFSET;
            }
            if (name.equals("intValue") || name.equals("longValue")) {
                return resolve(receiver, arguments, depth + 1);
            }
            return named(PropertyAccess.readProperty(call).orElse(name));
        }
        if (!JavaApiTypes.isMath(call)) {
            return UNKNOWN;
        }
        if (name.equals("toIntExact") && call.getArguments().size() == 1) {
            return resolve(call.getArgument(0), arguments, depth + 1);
        }
        if (call.getArguments().size() != 2) {
            return UNKNOWN;
        }
        Expression left = call.getArgument(0);
        Expression right = call.getArgument(1);
        if (name.equals("multiplyExact")) {
            return combine(BinaryExpr.Operator.MULTIPLY, left, right, arguments, depth + 1);
        }
        if (name.equals("max") || name.equals("min")) {
            if (ConstantValues.evaluate(left).isPresent()) {
                return resolve(right, arguments, depth + 1);
            }
            if (ConstantValues.evaluate(right).isPresent()) {
                return resolve(left, arguments, depth + 1);
            }
        }
        return UNKNOWN;
    }

    public static PageRole combine(BinaryExpr.Operator operator, Expression left, Expression right,
                                   Map<Node, Expression> arguments, int depth) {
        if (operator == BinaryExpr.Operator.PLUS || operator == BinaryExpr.Operator.MINUS) {
            long adjustment = ValueOrigins.number(right);
            return adjustment >= 0 && adjustment <= 1 ? resolve(left, arguments, depth) : UNKNOWN;
        }
        if (operator != BinaryExpr.Operator.MULTIPLY) {
            return UNKNOWN;
        }
        PageRole first = resolve(left, arguments, depth);
        PageRole second = resolve(right, arguments, depth);
        return first == NUMBER && second == SIZE || first == SIZE && second == NUMBER ? OFFSET : UNKNOWN;
    }
}
