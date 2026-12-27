package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamChains;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.text.TextValues;

/** Контракт indexOf и lastIndexOf и проверки, исключающие неудачный поиск до использования индекса. */
public final class SearchIndex {
    private static final String REASON = "результат поиска";
    private static final Set<String> SEARCHES = Set.of("indexOf", "lastIndexOf");
    private static final Set<String> CHECKS = Set.of("contains", "startsWith", "endsWith", "matches");
    private static final Set<String> PRESERVES_ELEMENT = Set.of(
            "distinct", "sorted", "peek", "limit", "skip", "sequential", "parallel", "unordered");
    private static final Pattern REGEX_META = Pattern.compile("[\\\\.\\[\\]{}()*+?^$|]");
    private static final Pattern CONSTANT_NAME = Pattern.compile("[A-Z][A-Z_0-9]*");
    private static final Pattern NOT_FOUND_CONSTANT =
            Pattern.compile("(?i).*(not_?found|missing|absent|none|no_?index|no_?match|minus_?one|npos).*");
    private static final String FILE_TYPE = "java.io.File";

    private SearchIndex() {
    }

    public static boolean appliesTo(MethodCallExpr call) {
        return SEARCHES.contains(call.getNameAsString()) && call.getScope().isPresent();
    }

    public static FlowValue resultOf(MethodCallExpr search) {
        if (absolutePathSeparator(search)) {
            return FlowValue.number(0, FlowValue.MAX);
        }
        return FlowValue.number(-1, FlowValue.MAX).withReason(REASON, search);
    }

    // В абсолютном пути java.io.File есть системный разделитель. Поиск со смещением может его пропустить.
    public static boolean absolutePathSeparator(MethodCallExpr search) {
        if (search.getArguments().size() != 1
                || !(Nodes.unwrap(search.getArgument(0)) instanceof FieldAccessExpr field)
                || !("separator".equals(field.getNameAsString()) || "separatorChar".equals(field.getNameAsString()))
                || !(search.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr path)
                || !("getCanonicalPath".equals(path.getNameAsString()) || "getAbsolutePath".equals(path.getNameAsString()))
                || !path.getArguments().isEmpty()) {
            return false;
        }
        String owner = field.getScope().toString();
        if (!("File".equals(owner) || FILE_TYPE.equals(owner)) || LocalTypes.findDeclaration(field.getScope()).isPresent()) {
            return false;
        }
        if (field.getScope() instanceof NameExpr name && Types.resolveTypeName(name)
                .filter(type -> type.isReferenceType() && FILE_TYPE.equals(type.asReferenceType().getQualifiedName()))
                .isEmpty()) {
            return false;
        }
        return path.getScope().flatMap(Types::resolve)
                .filter(type -> type.isReferenceType() && FILE_TYPE.equals(type.asReferenceType().getQualifiedName()))
                .isPresent();
    }

    public static boolean mayBeMissing(FlowValue value) {
        return value.numeric() && value.min() == -1 && REASON.equals(value.reason());
    }

    // Значение чужой константы INDEX_NOT_FOUND неизвестно, но её сравнивают с результатом поиска.
    public static boolean isNotFoundConstant(Expression expression, FlowValue value, FlowValue other) {
        if (value.numeric() || !mayBeMissing(other)) {
            return false;
        }
        String name = expression instanceof NameExpr constant
                ? constant.getNameAsString()
                : expression instanceof FieldAccessExpr access ? access.getNameAsString() : "";
        return NOT_FOUND_CONSTANT.matcher(name).matches();
    }

    public static boolean isUnchecked(FlowValue index, Node place) {
        if (!mayBeMissing(index)) {
            return false;
        }
        if (!(index.origin() instanceof MethodCallExpr search)
                || search.getScope().isEmpty() || search.getArguments().isEmpty()) {
            return true;
        }
        Expression receiver = Nodes.unwrap(search.getScope().get());
        Guard guard = new Guard(search, receiver, Nodes.unwrap(search.getArgument(0)));
        // В url.contains("?") ? url.indexOf("?") : url.length() проверка окружает сам поиск.
        return !guard.protects(place) && (place == search || !guard.protects(search))
                && !fromRegexGroup(place, search, receiver.toString());
    }

    /** Проверка должна доказывать успех именно этого поиска на пути, ведущем к использованию. */
    public record Guard(MethodCallExpr search, Expression receiver, Expression needle) {
        public boolean protects(Node place) {
            return Guards.isProven(place, this::proves, call -> false) || filteredEarlier(place);
        }

        public boolean proves(Expression condition, boolean truth) {
            if (condition instanceof MethodCallExpr call) {
                if (call.getScope().isEmpty() || call.getScope().get().isThisExpr()) {
                    return helperProves(call, truth);
                }
                return truth && matchesCheck(call, receiver);
            }
            if (condition instanceof BinaryExpr comparison) {
                return excludesMissing(comparison.getLeft(), comparison.getRight(), comparison.getOperator(), truth, true)
                        || excludesMissing(comparison.getRight(), comparison.getLeft(), comparison.getOperator(), truth, false);
            }
            return false;
        }

        public boolean matchesCheck(MethodCallExpr check, Expression expectedReceiver) {
            // contains(".") ничего не гарантирует для indexOf('.', start).
            if (search.getArguments().size() != 1 || check.getArguments().size() != 1
                    || !CHECKS.contains(check.getNameAsString())
                    || check.getScope().filter(checked -> sameReceiver(checked, expectedReceiver)).isEmpty()) {
                return false;
            }
            Expression checked = Nodes.unwrap(check.getArgument(0));
            String part = literal(needle);
            String content = literal(checked);
            if ("matches".equals(check.getNameAsString())) {
                // Регулярное выражение "." допускает любой символ, а не только точку.
                return part != null && content != null && (content.equals(Pattern.quote(part))
                        || content.equals(part) && !REGEX_META.matcher(content).find());
            }
            return sameNeedle(checked) || part != null && content != null && content.contains(part);
        }

        // Для pos >= 0, -1 != pos и противоположной ветки pos == -1 подставляем результат неудачи.
        public boolean excludesMissing(Expression candidate, Expression bound, BinaryExpr.Operator operator,
                                       boolean truth, boolean indexOnLeft) {
            Expression value = Nodes.unwrap(candidate);
            if (value instanceof NameExpr) {
                value = ConstantOperations.stable(value);
            }
            if (value == null || !(Nodes.unwrap(value) instanceof MethodCallExpr other) || !sameSearch(other)) {
                return false;
            }
            Long limit = ConstantOperations.number(bound);
            if (limit == null) {
                return false;
            }
            int order = indexOnLeft ? Long.compare(-1, limit) : Long.compare(limit, -1);
            return switch (operator) {
                case EQUALS -> (order == 0) != truth;
                case NOT_EQUALS -> (order != 0) != truth;
                case LESS -> (order < 0) != truth;
                case LESS_EQUALS -> (order <= 0) != truth;
                case GREATER -> (order > 0) != truth;
                case GREATER_EQUALS -> (order >= 0) != truth;
                default -> false;
            };
        }

        public boolean sameSearch(MethodCallExpr other) {
            if (other == search) {
                return true;
            }
            if (other.equals(search) && other.getArguments().size() != 1) {
                return sameReceiver(other.getScope().orElseThrow(), receiver)
                        && java.util.stream.IntStream.range(0, search.getArguments().size())
                        .allMatch(i -> unchanged(other.getArgument(i), search.getArgument(i)));
            }
            if (search.getArguments().size() != 1 || other.getArguments().size() != 1
                    || !appliesTo(other) || !sameReceiver(other.getScope().orElseThrow(), receiver)) {
                return false;
            }
            Expression checked = Nodes.unwrap(other.getArgument(0));
            String value = literal(checked);
            if (sameNeedle(checked) || value != null && value.equals(literal(needle))) {
                return true;
            }
            // При повторном поиске в той же строке значение внешней константы может быть недоступно.
            return checked instanceof FieldAccessExpr field && literal(needle) != null
                    && CONSTANT_NAME.matcher(field.getNameAsString()).matches()
                    && LocalTypes.findDeclaration(field).isEmpty();
        }

        private boolean sameReceiver(Expression checked, Expression expected) {
            // Отдельное дерево используется при подстановке параметра предиката.
            if (expected.getParentNode().isEmpty()) {
                return expected.equals(Nodes.unwrap(checked));
            }
            return unchanged(checked, expected) || TextValues.preserves(checked, expected, literal(needle));
        }

        private boolean sameNeedle(Expression checked) {
            return unchanged(checked, needle);
        }

        private boolean unchanged(Expression checked, Expression expected) {
            Expression left = Nodes.unwrap(checked);
            Expression right = Nodes.unwrap(expected);
            if (left instanceof NameExpr && right instanceof NameExpr
                    && LocalTypes.findDeclaration(right).isPresent()) {
                return TextValues.same(left, right);
            }
            return left.equals(right);
        }

        // Учитываем локальный предикат с одним return и связываем его параметр с аргументом вызова.
        public boolean helperProves(MethodCallExpr call, boolean truth) {
            TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
            if (owner == null || call.getArguments().size() != 1 || !sameReceiver(call.getArgument(0), receiver)) {
                return false;
            }
            for (MethodDeclaration method : owner.getMethodsByName(call.getNameAsString())) {
                if (method.getParameters().size() != 1) {
                    continue;
                }
                Optional<Expression> returned = method.getBody()
                        .filter(body -> body.getStatements().size() == 1 && body.getStatement(0).isReturnStmt())
                        .flatMap(body -> body.getStatement(0).asReturnStmt().getExpression());
                if (returned.isPresent() && checksParameter(returned.get(), truth, method.getParameter(0).getNameAsString())) {
                    return true;
                }
            }
            return false;
        }

        public boolean checksParameter(Expression predicate, boolean truth, String parameter) {
            NameExpr expected = new NameExpr(parameter);
            return Guards.implies(predicate, truth, (test, positive) -> positive
                    && test instanceof MethodCallExpr check && matchesCheck(check, expected));
        }

        public boolean filteredEarlier(Node place) {
            LambdaExpr usage = place.findAncestor(LambdaExpr.class).orElse(null);
            if (usage == null || usage.getParameters().size() != 1
                    || !(receiver instanceof NameExpr name)
                    || !usage.getParameter(0).getNameAsString().equals(name.getNameAsString())
                    || !(usage.getParentNode().orElse(null) instanceof MethodCallExpr operation)) {
                return false;
            }
            for (MethodCallExpr step : StreamChains.callsBefore(operation)) {
                if (!"filter".equals(step.getNameAsString())) {
                    if (!PRESERVES_ELEMENT.contains(step.getNameAsString())) {
                        break;
                    }
                    continue;
                }
                if (step.getArguments().size() == 1 && step.getArgument(0) instanceof LambdaExpr filter
                        && filter.getParameters().size() == 1 && filter.getExpressionBody().isPresent()
                        && checksParameter(filter.getExpressionBody().get(), true, filter.getParameter(0).getNameAsString())) {
                    return true;
                }
            }
            return false;
        }
    }

    public static String literal(Expression expression) {
        if (expression instanceof StringLiteralExpr string) {
            return string.asString();
        }
        if (expression instanceof CharLiteralExpr character) {
            return String.valueOf(character.asChar());
        }
        return null;
    }

    // Место поиска и место использования обычно в одном методе. Просматриваем его тело только один раз.
    public static boolean fromRegexGroup(Node place, Node origin, String receiver) {
        Node owner = place.findAncestor(CallableDeclaration.class).orElse(null);
        if (hasGroupInitializer(owner, receiver)) {
            return true;
        }
        Node source = origin == null ? null : origin.findAncestor(CallableDeclaration.class).orElse(null);
        return source != owner && hasGroupInitializer(source, receiver);
    }

    public static boolean hasGroupInitializer(Node owner, String receiver) {
        return owner != null && owner.findFirst(VariableDeclarator.class,
                variable -> variable.getNameAsString().equals(receiver) && variable.getInitializer()
                        .filter(initializer -> initializer instanceof MethodCallExpr call
                                && "group".equals(call.getNameAsString()))
                        .isPresent()).isPresent();
    }
}
