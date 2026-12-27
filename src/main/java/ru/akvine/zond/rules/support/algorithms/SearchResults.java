package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Трактовка кода отсутствующего элемента и проверка индекса до фактического чтения. */
public final class SearchResults {
    private static final Set<String> LISTS = Set.of("List", "ArrayList", "LinkedList", "Vector",
            "CopyOnWriteArrayList", "Stack");

    private final Review scan;
    private final Node method;
    private final Map<MethodCallExpr, SearchInput.Order> orders = new IdentityHashMap<>();
    private final SearchInsertions insertions = new SearchInsertions(this::search, this::definitions);
    private ReachingDefinitions reaching;

    private SearchResults(Review scan, Node method) {
        this.scan = scan;
        this.method = method;
    }

    public static void sentinels(Review scan) {
        methods(scan).forEach(check -> check.method.findAll(BinaryExpr.class).forEach(check::sentinel));
    }

    public static void indexes(Review scan) {
        for (SearchResults check : methods(scan)) {
            for (ArrayAccessExpr read : check.method.findAll(ArrayAccessExpr.class)) {
                check.access(read, read.getIndex(), read.getName());
            }
            for (MethodCallExpr get : check.method.findAll(MethodCallExpr.class)) {
                if (get.getNameAsString().equals("get") && get.getArguments().size() == 1 && get.getScope().isPresent()) {
                    check.access(get, get.getArgument(0), get.getScope().get());
                }
            }
        }
    }

    private static List<SearchResults> methods(Review scan) {
        List<SearchResults> checks = new ArrayList<>();
        Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        scan.calls("binarySearch").filter(SearchInput::jdk).forEach(search -> Nodes.enclosingCallable(search)
                .filter(seen::add).ifPresent(owner -> checks.add(new SearchResults(scan, owner))));
        return checks;
    }

    private void access(Expression access, Expression index, Expression container) {
        MethodCallExpr call = search(index);
        if (Nodes.enclosingCallable(access).orElse(null) != method) {
            return;
        }
        if (call == null) {
            if (insertions.unchecked(access, index, container)) {
                scan.reportAt(access, "При отсутствии ключа точка вставки может совпасть с размером контейнера. "
                        + "Проверьте верхнюю границу индекса перед чтением.");
            }
            return;
        }
        if (access instanceof MethodCallExpr && !SearchInput.same(container, call.getArgument(0))
                && !LibraryTypes.matches(container, LISTS)) {
            return;
        }
        SearchInput.Order order = orders.computeIfAbsent(call, SearchInput::order);
        if (order.found() || order.inversion() || Guards.guardedByBranch(access,
                (test, truth) -> safe(test, truth, call))) {
            return;
        }
        BinaryExpr partial = partialCheck(access, call);
        if (partial != null) {
            scan.reportAt(partial, "Проверка исключает только -1. Другое отрицательное значение binarySearch "
                    + "попадает в обращение по индексу. Проверьте результат на >= 0.");
            return;
        }
        scan.reportAt(access, "Результат binarySearch передан как индекс. Если ключа нет, значение отрицательное. "
                + "Проверьте результат на >= 0 до обращения к элементу.");
    }

    private BinaryExpr partialCheck(Expression access, MethodCallExpr call) {
        List<BinaryExpr> matches = new ArrayList<>();
        boolean checked = Guards.guardedByBranch(access, (test, truth) -> {
            if (!(test instanceof BinaryExpr relation)
                    || relation.getOperator() != (truth ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)) {
                return false;
            }
            boolean partial = search(relation.getLeft()) == call
                    && Long.valueOf(-1).equals(SearchInput.literal(relation.getRight()))
                    || search(relation.getRight()) == call
                    && Long.valueOf(-1).equals(SearchInput.literal(relation.getLeft()));
            if (partial) {
                matches.add(relation);
            }
            return partial;
        });
        return checked && matches.size() == 1 ? matches.getFirst() : null;
    }

    private void sentinel(BinaryExpr test) {
        if (Nodes.enclosingCallable(test).orElse(null) != method) {
            return;
        }
        MethodCallExpr call = search(test.getLeft());
        boolean left = call != null;
        if (!left) {
            call = search(test.getRight());
        }
        if (call == null) {
            return;
        }
        Object value = SearchInput.literal(left ? test.getRight() : test.getLeft());
        if (!(value instanceof Long limit)) {
            return;
        }
        BinaryExpr.Operator operation = test.getOperator();
        boolean minusOne = limit == -1 && (operation == BinaryExpr.Operator.EQUALS
                || operation == BinaryExpr.Operator.NOT_EQUALS);
        boolean skipsFirst = limit == 0 && operation == (left ? BinaryExpr.Operator.GREATER : BinaryExpr.Operator.LESS);
        if (!minusOne && !skipsFirst || !membership(test, skipsFirst)) {
            return;
        }
        SearchInput.Order order = orders.computeIfAbsent(call, SearchInput::order);
        if (order.inversion() || minusOne && order.found()) {
            return;
        }
        scan.reportAt(test, skipsFirst
                ? "Индекс 0 тоже означает найденный элемент. Для проверки наличия используйте результат >= 0."
                : "Отсутствующему ключу соответствует -(позиция вставки) - 1. Проверьте результат binarySearch "
                + "на < 0 или >= 0, иначе пропуск элемента в середине диапазона не распознаётся.");
    }

    private boolean membership(BinaryExpr test, boolean skipsFirst) {
        if (method instanceof MethodDeclaration declaration && declaration.getType().asString().equals("boolean")) {
            String name = declaration.getNameAsString().toLowerCase(Locale.ROOT);
            if (name.startsWith("contains") || name.startsWith("has") || name.startsWith("exists")
                    || name.contains("present") || name.contains("found") || name.contains("missing")) {
                return true;
            }
        }
        if (skipsFirst) {
            return false;
        }
        if (test.getParentNode().orElse(null) instanceof VariableDeclarator variable) {
            String name = variable.getNameAsString().toLowerCase(Locale.ROOT);
            return name.contains("found") || name.contains("exists") || name.contains("present") || name.contains("missing");
        }
        if (test.getParentNode().orElse(null) instanceof IfStmt branch) {
            Statement then = branch.getThenStmt();
            if (then.isBlockStmt() && then.asBlockStmt().getStatements().size() == 1) {
                then = then.asBlockStmt().getStatement(0);
            }
            return then.isReturnStmt() || then.isThrowStmt();
        }
        // Код -1 однозначно задаёт позицию вставки 0. Без признаков проверки наличия это допустимый контракт.
        return false;
    }

    private boolean safe(Expression test, boolean truth, MethodCallExpr expected) {
        if (!(test instanceof BinaryExpr relation)) {
            return false;
        }
        boolean left = search(relation.getLeft()) == expected;
        if (!left && search(relation.getRight()) != expected) {
            return false;
        }
        Object value = SearchInput.literal(left ? relation.getRight() : relation.getLeft());
        if (!(value instanceof Long limit)) {
            return false;
        }
        return switch (relation.getOperator()) {
            case EQUALS -> truth && limit >= 0;
            case NOT_EQUALS -> !truth && limit >= 0;
            case GREATER -> truth == left && limit >= (left ? -1 : 0);
            case GREATER_EQUALS -> truth == left && limit >= (left ? 0 : -1);
            case LESS -> truth != left && limit >= (left ? 0 : -1);
            case LESS_EQUALS -> truth != left && limit >= (left ? -1 : 0);
            default -> false;
        };
    }

    private Set<Node> definitions(NameExpr name) {
        if (reaching == null) {
            reaching = ReachingDefinitions.of(method);
        }
        return reaching.definitionsOf(name).orElse(Set.of());
    }

    private MethodCallExpr search(Expression input) {
        Expression current = input;
        for (int step = 0; step < 8; step++) {
            Expression value = LocalTypes.initialExpression(current);
            if (value instanceof MethodCallExpr call) {
                return SearchInput.jdk(call) ? call : null;
            }
            if (!(value instanceof NameExpr name)
                    || LocalTypes.findDeclaration(value).filter(ConstantValues::isReassigned).isEmpty()) {
                return null;
            }
            Set<Node> sites = definitions(name);
            if (sites.size() != 1) {
                return null;
            }
            Node site = sites.iterator().next();
            if (site instanceof VariableDeclarator variable && variable.getInitializer().isPresent()) {
                current = variable.getInitializer().get();
            } else if (site instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
                current = assignment.getValue();
            } else {
                return null;
            }
        }
        return null;
    }
}
