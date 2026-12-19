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
import lombok.experimental.UtilityClass;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Поиск элемента коллекции по ключу перебором: стрим с filter по равенству свойства либо цикл с таким же if.
 * Именно такой поиск заменяется на Map с мгновенным доступом по ключу.
 */
@UtilityClass
public class KeyLookups {
    private static final Set<String> STREAM_METHODS = Set.of("stream", "parallelStream");
    private static final String FILTER = "filter";
    private static final Set<String> MATCHERS = Set.of("anyMatch", "noneMatch");
    private static final Set<String> FINDERS = Set.of("findFirst", "findAny");
    private static final String EQUALS = "equals";
    private static final String ENUM_VALUES = "values";

    // Objects.equals(a, b) и его близнецы
    private static final Set<String> EQUALS_HELPERS = Set.of("Objects", "ObjectUtils", "StringUtils");
    private static final int HELPER_ARGUMENTS = 2;

    /**
     * Условие поиска: свойство элемента сравнивается со значением, которое от элемента не зависит
     *
     * @param property свойство элемента: customer.getId()
     * @param key      искомое значение: order.getCustomerId()
     */
    public record KeyMatch(Expression property, Expression key) {
    }

    /**
     * @param place      что показывать в находке: операция стрима либо цикл
     * @param collection коллекция, в которой ищут
     * @param findsOne   поиск останавливается на первом совпадении: findFirst, anyMatch, return или break в цикле
     */
    public record Lookup(Node place, Expression collection, List<KeyMatch> matches, boolean findsOne) {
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
                .filter(match -> LinearSources.isCollection(streamCall.getScope().orElseThrow())
                        && !LazyPipeline.dormant(operation.get()))
                .map(match -> new Lookup(
                        operation.get(), streamCall.getScope().get(), match, stopsAtFirst(operation.get())));
    }

    public Optional<Lookup> ofLoop(ForEachStmt loop) {
        return LookupLoop.of(loop).flatMap(pattern -> fromPattern(loop, pattern));
    }

    public Optional<Lookup> ofLoop(ForStmt loop) {
        return LookupLoop.of(loop).flatMap(pattern -> fromPattern(loop, pattern));
    }

    private Optional<Lookup> fromPattern(Statement loop, LookupLoop pattern) {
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
        return LinearSources.repeatedSource(lookup.place(), lookup.collection())
                .filter(iteration -> !Nodes.isInNestedScope(lookup.place(), iteration))
                .filter(iteration -> lookup.matches().stream().anyMatch(match -> varyingKey(iteration, match.key())))
                .filter(iteration -> !(lookup.place() instanceof Statement) || !Loops.endsIteration(lookup.collection()))
                .isPresent();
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
                match(binary.getLeft(), binary.getRight(), element).ifPresent(matches::add);
            }
            return;
        }
        if (negated || !value.isMethodCallExpr() || !EQUALS.equals(value.asMethodCallExpr().getNameAsString())) {
            return;
        }
        MethodCallExpr call = value.asMethodCallExpr();
        boolean helper = call.getArguments().size() == HELPER_ARGUMENTS
                && call.getScope().map(MethodCalls::receiverName).filter(EQUALS_HELPERS::contains).isPresent();
        if (helper) {
            match(call.getArgument(0), call.getArgument(1), element).ifPresent(matches::add);
        } else if (call.getArguments().size() == 1 && call.getScope().isPresent()) {
            match(call.getScope().get(), call.getArgument(0), element).ifPresent(matches::add);
        }
    }

    private Optional<KeyMatch> match(Expression left, Expression right, Predicate<Expression> element) {
        if (isProperty(left, element) && independentKey(right, element)) {
            return Optional.of(new KeyMatch(Nodes.unwrap(left), Nodes.unwrap(right)));
        }
        return isProperty(right, element) && independentKey(left, element)
                ? Optional.of(new KeyMatch(Nodes.unwrap(right), Nodes.unwrap(left)))
                : Optional.empty();
    }

    // У row.kind == DEFAULT && row.id == order.id первое сравнение не должно заслонять ключ.
    private boolean independentKey(Expression key, Predicate<Expression> element) {
        return key.findFirst(Expression.class, element).isEmpty()
                && key.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(name)
                        .filter(declaration -> !(declaration.getParentNode().orElse(null) instanceof FieldDeclaration))
                        .isPresent()).isPresent();
    }

    // item.getId(), item.getOwner().getId(), item.id: значение читается из самого элемента.
    // Сам элемент ключом не считается: поиск элемента целиком - это contains, для него нужен Set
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
