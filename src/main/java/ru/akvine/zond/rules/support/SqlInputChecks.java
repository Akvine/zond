package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.Optional;
import java.util.Set;

/** Различает проверку имени и выбор заранее заданного фрагмента по внешнему ключу. */
public final class SqlInputChecks {
    private static final Set<String> MEMBERSHIP = Set.of("contains", "containsKey");
    private static final int MAX_DEPTH = 12;

    private SqlInputChecks() {
    }

    public static boolean checksValue(MethodCallExpr check, String variable) {
        if (!MEMBERSHIP.contains(check.getNameAsString())) {
            return true;
        }
        // value.contains("id") проверяет только подстроку. Для списка допустимых имён важен сам аргумент.
        if (check.getArguments().size() != 1 || check.getScope().isEmpty()) {
            return false;
        }
        Expression key = Nodes.unwrap(check.getArgument(0));
        if (!(key instanceof NameExpr name) || !name.getNameAsString().equals(variable)) {
            return false;
        }
        Expression collection = Nodes.unwrap(check.getScope().get());
        if (collection.isNameExpr() && collection.asNameExpr().getNameAsString().equals(variable)
                || collection.isStringLiteralExpr() || LocalTypes.typeOf(collection).filter("String"::equals).isPresent()) {
            return false;
        }
        return LocalTypes.findDeclaration(key).filter(ConstantValues::isReassigned).isEmpty();
    }

    public static boolean predefined(Expression expression) {
        return predefined(Nodes.unwrap(expression), 0);
    }

    /** Отдельные допустимые примеры не доказывают, что известны все возможные значения. */
    public static boolean fixedAlternatives(Expression expression) {
        QueryFragments model = new QueryVariants().alternatives(expression);
        return model.complete() && !model.symbolic() && !model.variants().isEmpty();
    }

    public static boolean predefined(Expression value, int depth) {
        if (depth >= MAX_DEPTH) {
            return false;
        }
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            return stableInitializer(value).filter(init -> predefined(init, depth + 1)).isPresent();
        }
        if (value.isSwitchExpr() || value.isConditionalExpr()) {
            return fixedAlternatives(value);
        }
        if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return false;
        }
        String method = call.getNameAsString();
        if (method.equals("format") || method.equals("formatted")) {
            return fixedAlternatives(call);
        }
        if (method.equals("getOrDefault") && call.getArguments().size() == 2) {
            if (QueryTexts.constant(call.getArgument(1)).isEmpty()) {
                return false;
            }
        } else if (!method.equals("get") || call.getArguments().size() != 1) {
            return false;
        }
        Expression source = Nodes.unwrap(call.getScope().get());
        if (source.isNameExpr() || source.isFieldAccessExpr()) {
            source = stableInitializer(source).orElse(source);
        }
        if (!(source instanceof MethodCallExpr factory) || !mapFactory(factory)) {
            return false;
        }
        if (factory.getNameAsString().equals("of") && factory.getArguments().size() % 2 == 0) {
            for (int i = 1; i < factory.getArguments().size(); i += 2) {
                if (QueryTexts.constant(factory.getArgument(i)).isEmpty()) {
                    return false;
                }
            }
            return true;
        }
        if (!factory.getNameAsString().equals("ofEntries")) {
            return false;
        }
        for (Expression element : factory.getArguments()) {
            if (!(element instanceof MethodCallExpr entry) || !mapFactory(entry)
                    || !entry.getNameAsString().equals("entry") || entry.getArguments().size() != 2
                    || QueryTexts.constant(entry.getArgument(1)).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    public static Optional<Expression> stableInitializer(Expression use) {
        return QueryConstants.variable(use).filter(QueryConstants::stable)
                .flatMap(VariableDeclarator::getInitializer).map(Nodes::unwrap);
    }

    public static boolean mapFactory(MethodCallExpr call) {
        return call.getScope().filter(scope -> QueryStringCalls.type(scope, "Map")).isPresent();
    }
}
