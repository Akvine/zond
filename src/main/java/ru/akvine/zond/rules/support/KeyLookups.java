package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.WhileStmt;
import lombok.experimental.UtilityClass;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Поиск элемента коллекции по ключу перебором: стрим с filter по равенству свойства либо цикл с таким же if.
 * Индекс должен сохранять способ сравнения и порядок обработки совпадений.
 */
@UtilityClass
public class KeyLookups {
    private static final Set<String> STREAM_METHODS = Set.of("stream", "parallelStream");
    private static final String FILTER = "filter";
    private static final Set<String> MATCHERS = Set.of("anyMatch", "noneMatch");
    private static final Set<String> FINDERS = Set.of("findFirst", "findAny");
    private static final String EQUALS = "equals";
    private static final Set<String> NUMERIC_TYPES = Set.of("Integer", "Long", "Double", "Float",
            "Byte", "Short", "Character", "Boolean");
    private static final String ENUM_VALUES = "values";

    // Objects.equals(a, b) и его близнецы
    private static final Set<String> EQUALS_HELPERS = Set.of("Objects", "ObjectUtils", "StringUtils");
    private static final int HELPER_ARGUMENTS = 2;

    public enum Equality {
        VALUE, OPERATOR, ORDER, IGNORE_CASE
    }

    /**
     * Условие поиска: свойство элемента сравнивается со значением, которое от элемента не зависит
     *
     * @param property свойство элемента: customer.getId()
     * @param key      искомое значение: order.getCustomerId()
     */
    public record KeyMatch(Expression property, Expression key, Equality equality, boolean whole) {
    }

    /**
     * @param place      что показывать в находке: операция стрима либо цикл
     * @param collection коллекция, в которой ищут
     * @param findsOne   поиск останавливается на первом совпадении: findFirst, anyMatch, return или break в цикле
     */
    public record Lookup(Node place, Expression collection, List<KeyMatch> matches, boolean findsOne) {
        public boolean uses(Equality equality) {
            return matches.stream().anyMatch(match -> match.equality() == equality);
        }

        public boolean whole() {
            return matches.size() == 1 && matches.getFirst().whole();
        }

        public List<Expression> keys() {
            return matches.stream().map(KeyMatch::key).toList();
        }

        public List<String> properties() {
            return matches.stream().map(match -> Nodes.text(match.property())).toList();
        }
    }

    /**
     * @param streamCall вызов stream() у коллекции
     * @return поиск по ключу, если сразу за stream() идет filter либо anyMatch с равенством свойства элемента
     */
    public Optional<Lookup> ofStream(MethodCallExpr streamCall) {
        if (!STREAM_METHODS.contains(streamCall.getNameAsString()) || !streamCall.getArguments().isEmpty()
                || streamCall.getScope().isEmpty()) {
            return Optional.empty();
        }
        Optional<MethodCallExpr> operation = nextInChain(streamCall)
                .filter(next -> FILTER.equals(next.getNameAsString()) || MATCHERS.contains(next.getNameAsString()))
                .filter(next -> next.getArguments().size() == 1 && next.getArgument(0).isLambdaExpr());
        if (operation.isEmpty()) {
            return Optional.empty();
        }
        LambdaExpr lambda = operation.get().getArgument(0).asLambdaExpr();
        if (lambda.getParameters().size() != 1) {
            return Optional.empty();
        }
        String element = lambda.getParameter(0).getNameAsString();
        return conditionOf(lambda)
                .flatMap(condition -> findKeys(condition, LookupLoop.named(element), false))
                .filter(match -> (LinearSources.isCollection(streamCall.getScope().orElseThrow())
                        || CollectionProperty.isCollection(streamCall.getScope().orElseThrow()))
                        && !LazyPipeline.dormant(operation.get())
                        && !StreamDemand.at(operation.get(), 0).skipped())
                .map(match -> new Lookup(
                        operation.get(), streamCall.getScope().get(), match, stopsAtFirst(operation.get())));
    }

    public Optional<Lookup> ofOperation(MethodCallExpr call) {
        if (call.getNameAsString().equals("forEach")) {
            return LookupLoop.of(call).flatMap(pattern -> fromPattern(call, pattern));
        }
        return ofStream(call);
    }

    public Optional<Lookup> ofLoop(WhileStmt loop) {
        return LookupLoop.of(loop).flatMap(pattern -> fromPattern(loop, pattern));
    }

    public Optional<Lookup> ofLoop(ForEachStmt loop) {
        return LookupLoop.of(loop).flatMap(pattern -> fromPattern(loop, pattern));
    }

    public Optional<Lookup> ofLoop(ForStmt loop) {
        return LookupLoop.of(loop).flatMap(pattern -> fromPattern(loop, pattern));
    }

    public Optional<Lookup> fromPattern(Node loop, LookupLoop pattern) {
        return findKeys(pattern.condition(), pattern.element(), pattern.skipMismatch())
                // Номер позиции в списке не является внешним ключом поиска.
                .filter(matches -> matches.stream().noneMatch(match -> match.key().findFirst(NameExpr.class,
                        name -> LocalTypes.findDeclaration(name)
                                .filter(declaration -> Nodes.isInside(declaration, loop)).isPresent()).isPresent()))
                .map(match -> new Lookup(loop, pattern.source(), match, pattern.stopsAtMatch()));
    }

    /**
     * Поиск повторяется на каждой итерации внешнего цикла: коллекция объявлена до него, а искомое значение
     * на каждой итерации свое. Вместе с циклом это O(N×M).
     */
    public boolean isRepeated(Lookup lookup) {
        return isRepeated(lookup, 0);
    }

    public boolean isRepeated(Lookup lookup, int targetJava) {
        return LookupRepeat.active(lookup.place()) && LookupRepeat.iteration(lookup.place(), targetJava)
                .filter(iteration -> LookupRepeat.repeated(lookup.place(), iteration,
                        Optional.of(lookup.collection()), lookup.keys())).isPresent();
    }

    public boolean varyingKey(Node iteration, Expression key) {
        return !isShort(iteration) && key.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(name)
                .filter(declaration -> Nodes.isInside(declaration, iteration)).isPresent()).isPresent()
                && ConstantValues.evaluate(key).isEmpty();
    }

    // Перебор значений перечисления или значений, перечисленных в коде, короток: O(N×M) из него не выйдет
    private boolean isShort(Node iteration) {
        if (IterationBounds.isSmallIteration(iteration)) {
            return true;
        }
        if (!(iteration instanceof ForEachStmt loop)) {
            return false;
        }
        Expression iterable = Nodes.unwrap(loop.getIterable());
        if (iterable.isMethodCallExpr()) {
            // Status.values() - перечисление; orders.values() - значения Map, их может быть сколько угодно
            MethodCallExpr call = iterable.asMethodCallExpr();
            boolean ofType = call.getScope()
                    .map(MethodCalls::receiverName)
                    .filter(owner -> !owner.isEmpty() && Character.isLowerCase(owner.charAt(0)))
                    .isEmpty();
            return ENUM_VALUES.equals(call.getNameAsString()) && call.getArguments().isEmpty() && ofType;
        }
        return false;
    }

    public boolean stableCollection(Node declaration) {
        return !LinearSources.isSmall(declaration) && !ConstantValues.isReassigned(declaration);
    }

    private Optional<List<KeyMatch>> findKeys(Expression condition, Predicate<Expression> element, boolean negated) {
        List<KeyMatch> matches = new ArrayList<>();
        collectKeys(condition, element, negated, matches);
        return matches.isEmpty() ? Optional.empty() : Optional.of(List.copyOf(matches));
    }

    // a && b может задавать составной ключ, а a || b нельзя заменить поиском по одной паре.
    private void collectKeys(Expression condition, Predicate<Expression> element, boolean negated, List<KeyMatch> matches) {
        Expression value = Nodes.unwrap(condition);
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            collectKeys(unary.getExpression(), element, !negated, matches);
            return;
        }
        if (value.isBinaryExpr()) {
            BinaryExpr binary = value.asBinaryExpr();
            if (binary.getOperator() == (negated ? BinaryExpr.Operator.OR : BinaryExpr.Operator.AND)) {
                collectKeys(binary.getLeft(), element, negated, matches);
                collectKeys(binary.getRight(), element, negated, matches);
            } else if (binary.getOperator() == (negated ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)) {
                comparison(binary, element).ifPresent(matches::add);
            }
            return;
        }
        if (negated || !(value instanceof MethodCallExpr call)) {
            return;
        }
        String method = call.getNameAsString();
        if (method.equals(EQUALS) && call.getArguments().size() == HELPER_ARGUMENTS
                && (call.getScope().map(MethodCalls::receiverName).filter(EQUALS_HELPERS::contains).isPresent()
                || LibrarySymbols.on(call, "java.util.Objects"))) {
            match(call.getArgument(0), call.getArgument(1), element, Equality.VALUE).ifPresent(matches::add);
        } else if ((method.equals(EQUALS) || method.equals("equalsIgnoreCase"))
                && call.getArguments().size() == 1 && call.getScope().isPresent()) {
            Equality equality = method.equals(EQUALS) ? Equality.VALUE : Equality.IGNORE_CASE;
            match(call.getScope().get(), call.getArgument(0), element, equality).ifPresent(matches::add);
        }
    }

    public Optional<KeyMatch> comparison(BinaryExpr binary, Predicate<Expression> element) {
        Expression left = Nodes.unwrap(binary.getLeft());
        Expression right = Nodes.unwrap(binary.getRight());
        if (left instanceof MethodCallExpr call && IterationBounds.nonNegative(right) == 0) {
            return equalOrdering(call, element);
        }
        if (right instanceof MethodCallExpr call && IterationBounds.nonNegative(left) == 0) {
            return equalOrdering(call, element);
        }
        return match(left, right, element, Equality.OPERATOR);
    }

    public Optional<KeyMatch> equalOrdering(MethodCallExpr call, Predicate<Expression> element) {
        String name = call.getNameAsString();
        if (call.getArguments().size() == 1 && call.getScope().isPresent()
                && (name.equals("compareTo") || name.equals("compareToIgnoreCase"))) {
            Equality equality = name.equals("compareTo") ? Equality.ORDER : Equality.IGNORE_CASE;
            return match(call.getScope().get(), call.getArgument(0), element, equality);
        }
        if (name.equals("compare") && call.getArguments().size() == 2
                && call.getScope().map(MethodCalls::receiverName).filter(NUMERIC_TYPES::contains)
                .filter(owner -> LibrarySymbols.on(call, "java.lang." + owner)).isPresent()) {
            return match(call.getArgument(0), call.getArgument(1), element, Equality.ORDER);
        }
        return Optional.empty();
    }

    public Optional<KeyMatch> match(Expression left, Expression right, Predicate<Expression> element, Equality equality) {
        return property(Nodes.unwrap(left), Nodes.unwrap(right), element, equality)
                .or(() -> property(Nodes.unwrap(right), Nodes.unwrap(left), element, equality));
    }

    public Optional<KeyMatch> property(Expression property, Expression key, Predicate<Expression> element, Equality equality) {
        boolean whole = element.test(property);
        if ((whole ? equality == Equality.OPERATOR : !isProperty(property, element)) || !independentKey(key, element)) {
            return Optional.empty();
        }
        return Optional.of(new KeyMatch(property, key, equality, whole));
    }

    // У row.kind == DEFAULT && row.id == order.id первое сравнение не должно заслонять ключ.
    private boolean independentKey(Expression key, Predicate<Expression> element) {
        return key.findFirst(Expression.class, element).isEmpty()
                && key.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(name)
                        .filter(declaration -> !(declaration.getParentNode().orElse(null) instanceof FieldDeclaration))
                        .isPresent()).isPresent();
    }

    // item.getId(), item.getOwner().getId(), item.id: значение читается из самого элемента.
    private boolean isProperty(Expression expression, Predicate<Expression> element) {
        Expression value = Nodes.unwrap(expression);
        if (value.isMethodCallExpr()) {
            MethodCallExpr call = value.asMethodCallExpr();
            return call.getArguments().isEmpty()
                    && call.getScope().filter(scope -> element.test(Nodes.unwrap(scope)) || isProperty(scope, element)).isPresent();
        }
        if (value.isFieldAccessExpr()) {
            Expression scope = value.asFieldAccessExpr().getScope();
            return element.test(Nodes.unwrap(scope)) || isProperty(scope, element);
        }
        return false;
    }

    // item -> условие либо item -> { return условие; }
    private Optional<Expression> conditionOf(LambdaExpr lambda) {
        if (lambda.getExpressionBody().isPresent()) {
            return lambda.getExpressionBody();
        }
        return Optional.of(lambda.getBody())
                .filter(Statement::isBlockStmt)
                .map(Statement::asBlockStmt)
                .filter(block -> block.getStatements().size() == 1 && block.getStatement(0).isReturnStmt())
                .flatMap(block -> block.getStatement(0).asReturnStmt().getExpression());
    }

    // stream().filter(...).findFirst(): следующая операция цепочки - та, для которой текущая служит объектом вызова
    private Optional<MethodCallExpr> nextInChain(MethodCallExpr call) {
        return call.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr)
                .map(parent -> (MethodCallExpr) parent)
                .filter(parent -> parent.getScope().filter(scope -> scope == call).isPresent());
    }

    private boolean stopsAtFirst(MethodCallExpr operation) {
        if (MATCHERS.contains(operation.getNameAsString())) {
            return true;
        }
        Optional<MethodCallExpr> next = nextInChain(operation);
        while (next.isPresent()) {
            if (FINDERS.contains(next.get().getNameAsString())) {
                return true;
            }
            next = nextInChain(next.get());
        }
        return false;
    }
}
