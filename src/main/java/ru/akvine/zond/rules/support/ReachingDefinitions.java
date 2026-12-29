package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.SwitchNode;
import com.github.javaparser.ast.stmt.AssertStmt;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.LabeledStmt;
import com.github.javaparser.ast.stmt.LocalClassDeclarationStmt;
import com.github.javaparser.ast.stmt.LocalRecordDeclarationStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.ast.stmt.YieldStmt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Достигающие определения внутри метода: какие присваивания переменной могут дойти до места, где ее читают.
 * <p>
 * Метод проходится в порядке выполнения: в ветке if и case - свое состояние, после развилки состояния
 * сливаются; ветка с известным заранее условием (if (false), switch по известному значению) не выполняется;
 * return, throw, break и continue обрывают путь; тело цикла проходится, пока множества не перестанут расти;
 * в catch доходит все, что присвоено в try. Так bar = param; bar = "safe"; use(bar) - это "safe", а
 * if (cond) bar = param; use(bar) - и param, и прежнее значение.
 * <p>
 * Определение - это узел: объявление переменной (VariableDeclarator), присваивание (AssignExpr), параметр
 * метода или лямбды. Отслеживаются только параметры и локальные переменные самого метода; поля, переменные
 * внешнего метода во вложенном классе и переменные шаблона instanceof остаются без ответа
 */
public final class ReachingDefinitions {
    // Столько проходов по телу цикла хватает, чтобы множества перестали расти
    private static final int MAX_LOOP_PASSES = 4;

    private final Map<Node, Set<Node>> reaching = new IdentityHashMap<>();
    private Set<Node> visitedWrites;
    private final boolean separateUpdates;
    private final Set<String> tracked = new HashSet<>();
    private final DefinitionTransfers transfers = new DefinitionTransfers();

    /**
     * Переменная -> определения, которые до этой точки могут дойти
     */
    public static final class State {
        private final Map<String, DefinitionSites> definitions = new HashMap<>();

        public State copy() {
            State copy = new State();
            definitions.forEach((name, nodes) -> copy.definitions.put(name, nodes.copy()));
            return copy;
        }

        public void define(String name, Node definition) {
            definitions.put(name, new DefinitionSites(definition));
        }

        public void add(String name, Node definition) {
            definitions.computeIfAbsent(name, key -> new DefinitionSites()).add(definition);
        }

        public void include(State other) {
            if (other != null) {
                other.definitions.forEach((name, nodes) ->
                        definitions.computeIfAbsent(name, key -> new DefinitionSites()).addAll(nodes));
            }
        }

        public void replaceWith(State other) {
            definitions.clear();
            if (other != null) {
                other.definitions.forEach((name, nodes) -> definitions.put(name, nodes.copy()));
            }
        }

        public boolean covers(State other) {
            return other.definitions.entrySet().stream().allMatch(entry -> definitions.containsKey(entry.getKey())
                    && definitions.get(entry.getKey()).containsAll(entry.getValue()));
        }

        public void retainNormalExit(State normal, BlockStmt cleanup) {
            definitions.forEach((name, values) -> {
                Set<Node> incoming = normal.definitions.get(name);
                values.removeIf(value -> (incoming == null || !incoming.contains(value))
                        && !Nodes.isInside(value, cleanup));
            });
        }
    }

    private final ArgumentFacts arguments;

    private ReachingDefinitions(boolean separateUpdates) {
        this(separateUpdates, null);
    }

    private ReachingDefinitions(boolean separateUpdates, ArgumentFacts arguments) {
        this.separateUpdates = separateUpdates;
        this.arguments = arguments;
    }

    public Optional<Boolean> conditionOf(Expression input) {
        return arguments == null ? ConstantValues.condition(input) : arguments.condition(input);
    }

    /**
     * @param callable метод, конструктор или блок инициализации
     */
    public static ReachingDefinitions of(Node callable) {
        ReachingDefinitions analysis = new ReachingDefinitions(false);
        analysis.analyze(callable);
        return analysis;
    }

    /** Достигающие записи для сравнения значений. Инкремент и составное присваивание меняют версию переменной. */
    public static ReachingDefinitions forValueReads(Node callable) {
        return forValueReads(callable, null);
    }

    public static ReachingDefinitions forValueReads(Node callable, ArgumentFacts arguments) {
        ReachingDefinitions analysis = new ReachingDefinitions(true, arguments);
        analysis.collectTracked(callable);
        analysis.analyze(callable);
        return analysis;
    }

    // Для поиска мёртвых записей x++ и x += n читают старое значение,
    // а следующему чтению передают уже новое определение.
    public static ReachingDefinitions forLocalWrites(Node callable, Set<String> names) {
        ReachingDefinitions analysis = new ReachingDefinitions(true);
        analysis.tracked.addAll(names);
        analysis.analyze(callable);
        return analysis;
    }

    /**
     * Достижимые записи, которые не доходят ни до одного чтения. Для составного присваивания
     * фиксируем чтение до записи, в том числе при повторном входе в тело цикла.
     */
    public static Set<Node> unreadWrites(Node callable, Set<String> names) {
        ReachingDefinitions analysis = new ReachingDefinitions(true);
        analysis.tracked.addAll(names);
        analysis.visitedWrites = new DefinitionSites();
        analysis.analyze(callable);
        for (Set<Node> consumed : analysis.reaching.values()) {
            for (Node definition : consumed) {
                analysis.visitedWrites.remove(definition);
            }
        }
        return Collections.unmodifiableSet(analysis.visitedWrites);
    }

    public void write(State state, String variable, Expression operation) {
        if (visitedWrites != null) {
            visitedWrites.add(operation);
        }
        state.define(variable, operation);
    }

    /**
     * @return определения, которые доходят до этого чтения переменной; пусто, если переменная не отслеживается
     * (поле, переменная внешнего метода) либо до чтения не дошло ни одного определения
     */
    public Optional<Set<Node>> definitionsOf(NameExpr usage) {
        return definitionsAt(usage);
    }

    public Optional<Set<Node>> definitionsAt(Node usage) {
        return Optional.ofNullable(reaching.get(usage)).map(Collections::unmodifiableSet);
    }

    private void analyze(Node callable) {
        if (!separateUpdates) {
            collectTracked(callable);
        }
        State state = new State();
        if (callable instanceof CallableDeclaration<?> declaration) {
            for (Parameter parameter : declaration.getParameters()) {
                state.define(parameter.getNameAsString(), parameter);
            }
        }
        callable.getChildNodes().stream()
                .filter(BlockStmt.class::isInstance)
                .map(BlockStmt.class::cast)
                .findFirst()
                .or(() -> callable instanceof InitializerDeclaration initializer ? Optional.of(initializer.getBody())
                        : Optional.empty())
                .ifPresent(body -> execute(body, state));
    }

    // Параметры и локальные переменные самого метода и его лямбд, без вложенных и анонимных классов
    private void collectTracked(Node callable) {
        callable.findAll(VariableDeclarator.class).stream()
                .filter(variable -> isOwn(variable, callable))
                .forEach(variable -> tracked.add(variable.getNameAsString()));
        callable.findAll(Parameter.class).stream()
                .filter(parameter -> isOwn(parameter, callable))
                .forEach(parameter -> tracked.add(parameter.getNameAsString()));
    }

    private boolean isOwn(Node node, Node callable) {
        Node current = node.getParentNode().orElse(null);
        while (current != null && current != callable) {
            if (current instanceof TypeDeclaration<?> || current instanceof ObjectCreationExpr creation
                    && creation.getAnonymousClassBody().isPresent()
                    && creation.getAnonymousClassBody().get().stream().anyMatch(member -> Nodes.isInside(node, member))) {
                return false;
            }
            current = current.getParentNode().orElse(null);
        }
        return current == callable;
    }

    // ---------------------------------------------------------------------------------------- операторы

    /**
     * @return состояние после оператора; null, если выполнение дальше не идет (return, throw, break, continue)
     */
    private State execute(Statement statement, State state) {
        if (statement instanceof BlockStmt block) {
            State current = state;
            for (Statement inner : block.getStatements()) {
                if (current == null) {
                    return null;
                }
                current = execute(inner, current);
            }
            return current;
        }
        if (statement instanceof ExpressionStmt expression) {
            visit(expression.getExpression(), state);
            return state;
        }
        if (statement instanceof IfStmt branch) {
            return executeIf(branch, state);
        }
        if (statement instanceof WhileStmt loop) {
            return loop(loop, loop.getCondition(), loop.getBody(), List.of(), null, state);
        }
        if (statement instanceof DoStmt loop) {
            return executeDoWhile(loop, state);
        }
        if (statement instanceof ForStmt loop) {
            loop.getInitialization().forEach(initialization -> visit(initialization, state));
            return loop(loop, loop.getCompare().orElse(null), loop.getBody(), loop.getUpdate(), null, state);
        }
        if (statement instanceof ForEachStmt loop) {
            visit(loop.getIterable(), state);
            return loop(loop, null, loop.getBody(), List.of(), loop.getVariable(), state);
        }
        if (statement instanceof SwitchStmt choice) {
            return executeSwitch(choice, state);
        }
        if (statement instanceof TryStmt attempt) {
            return executeTry(attempt, state);
        }
        if (statement instanceof ReturnStmt returned) {
            returned.getExpression().ifPresent(value -> visit(value, state));
            return null;
        }
        if (statement instanceof ThrowStmt thrown) {
            visit(thrown.getExpression(), state);
            return null;
        }
        if (statement instanceof YieldStmt yielded) {
            visit(yielded.getExpression(), state);
            transfers.transfer(yielded, state);
            return null;
        }
        if (statement instanceof BreakStmt || statement instanceof ContinueStmt) {
            transfers.transfer(statement, state);
            return null;
        }
        if (statement instanceof LabeledStmt labeled) {
            transfers.enter(labeled);
            State after = execute(labeled.getStatement(), state);
            return join(after, joinAll(transfers.leave().exits()));
        }
        if (statement instanceof SynchronizedStmt synchronizedStatement) {
            visit(synchronizedStatement.getExpression(), state);
            return execute(synchronizedStatement.getBody(), state);
        }
        if (statement instanceof AssertStmt assertion) {
            // При отключённых проверках не вычисляется даже условие. Сообщение
            // вычисляется только при AssertionError, с него нет нормального выхода.
            State enabled = state.copy();
            visit(assertion.getCheck(), enabled);
            Optional<Boolean> condition = conditionOf(assertion.getCheck());
            if (!condition.orElse(false)) {
                assertion.getMessage().ifPresent(message -> visit(message, enabled.copy()));
            }
            return condition.orElse(true) ? join(state, enabled) : state;
        }
        if (statement instanceof ExplicitConstructorInvocationStmt invocation) {
            invocation.getArguments().forEach(argument -> visit(argument, state));
            return state;
        }
        if (statement instanceof LocalClassDeclarationStmt || statement instanceof LocalRecordDeclarationStmt) {
            return state;
        }
        // В остальных операторах читаем дочерние выражения.
        statement.getChildNodes().stream()
                .filter(Expression.class::isInstance)
                .forEach(child -> visit((Expression) child, state));
        return state;
    }

    private State executeIf(IfStmt branch, State state) {
        visit(branch.getCondition(), state);
        Optional<Boolean> known = conditionOf(branch.getCondition());
        if (known.isPresent()) {
            if (known.get()) {
                return execute(branch.getThenStmt(), state);
            }
            return branch.getElseStmt().isPresent() ? execute(branch.getElseStmt().get(), state) : state;
        }
        State thenEnd = execute(branch.getThenStmt(), state.copy());
        State elseEnd = branch.getElseStmt().isPresent() ? execute(branch.getElseStmt().get(), state.copy()) : state;
        return join(thenEnd, elseEnd);
    }

    // У do-while нет пути непосредственно от входа к условию.
    public State executeDoWhile(DoStmt statement, State state) {
        transfers.enter(statement);
        State normal = execute(statement.getBody(), state);
        DefinitionTransfers.Scope completed = transfers.leave();
        State after = join(normal, joinAll(completed.continues()));
        State exit = joinAll(completed.exits());
        if (after == null) {
            return exit;
        }
        State repeated = loop(statement, statement.getCondition(), statement.getBody(), List.of(), null, after);
        return join(exit, repeated);
    }

    // Голова цикла копит все, что приходит с прошлых итераций; выход - с головы (условие ложно) и из break
    private State loop(Statement owner, Expression condition, Statement body, List<Expression> update,
                       VariableDeclarationExpr element, State entry) {
        Optional<Boolean> known = condition == null ? Optional.empty() : conditionOf(condition);
        if (known.filter(value -> !value).isPresent()) {
            visit(condition, entry);
            return entry;
        }
        boolean endless = known.orElse(false) || condition == null && element == null;
        State head = entry.copy();
        List<State> exits = new ArrayList<>();
        for (int pass = 0; pass < MAX_LOOP_PASSES; pass++) {
            State start = head.copy();
            if (condition != null) {
                visit(condition, start);
            }
            if (element != null) {
                element.getVariables().forEach(variable -> start.define(variable.getNameAsString(), variable));
            }
            transfers.enter(owner);
            State bodyEnd = execute(body, start.copy());
            DefinitionTransfers.Scope completed = transfers.leave();
            exits.addAll(completed.exits());
            State back = join(joinAll(completed.continues()), bodyEnd);
            if (back != null) {
                for (Expression step : update) {
                    visit(step, back);
                }
            }
            State next = join(head, back);
            if (!endless) {
                exits.add(start);
            }
            if (head.covers(next)) {
                break;
            }
            head = next;
        }
        return joinAll(exits);
    }

    private State executeSwitch(SwitchNode choice, State state) {
        visit(choice.getSelector(), state);
        Optional<List<SwitchEntry>> live = arguments == null ? ConstantValues.liveEntries(choice)
                : ConstantValues.liveEntries(choice, arguments.constant(choice.getSelector()));
        List<SwitchEntry> entries = live.orElseGet(choice::getEntries);
        boolean hasDefault = entries.stream().anyMatch(entry -> entry.getLabels().isEmpty());
        transfers.enter((Node) choice);
        List<State> exits = new ArrayList<>();
        State fallthrough = null;
        boolean first = true;
        for (SwitchEntry entry : entries) {
            boolean group = entry.getType() == SwitchEntry.Type.STATEMENT_GROUP;
            // После известного case к следующей метке можно попасть только из предыдущей ветки.
            State end = live.isPresent() && !first ? fallthrough : join(state, fallthrough);
            first = false;
            for (Statement inner : entry.getStatements()) {
                if (end == null) {
                    break;
                }
                end = execute(inner, end);
            }
            fallthrough = group ? end : null;
            if (!group && end != null) {
                exits.add(end);
            }
        }
        exits.addAll(transfers.leave().exits());
        if (fallthrough != null) {
            exits.add(fallthrough);
        }
        if (choice instanceof SwitchStmt && live.map(List::isEmpty).orElse(!hasDefault)) {
            exits.add(state);
        }
        return joinAll(exits);
    }

    // В catch доходит все, что успело присвоиться в try до исключения: считаем, что любое из присваиваний
    private State executeTry(TryStmt attempt, State state) {
        attempt.getResources().forEach(resource -> visit(resource, state));
        if (attempt.getFinallyBlock().isPresent()) {
            transfers.enter(attempt);
        }
        State tryEnd = execute(attempt.getTryBlock(), state.copy());
        State caught = state.copy();
        if (separateUpdates) {
            includeWrites(attempt.getTryBlock(), caught);
        } else {
            attempt.getTryBlock().findAll(AssignExpr.class).stream()
                    .filter(assignment -> assignment.getTarget() instanceof NameExpr name && tracked.contains(name.getNameAsString()))
                    .forEach(assignment -> caught.add(((NameExpr) assignment.getTarget()).getNameAsString(), assignment));
            attempt.getTryBlock().findAll(VariableDeclarator.class)
                    .forEach(variable -> caught.add(variable.getNameAsString(), variable));
        }
        State normal = tryEnd;
        for (CatchClause clause : attempt.getCatchClauses()) {
            State inCatch = caught.copy();
            inCatch.define(clause.getParameter().getNameAsString(), clause.getParameter());
            normal = join(normal, execute(clause.getBody(), inCatch));
        }
        if (attempt.getFinallyBlock().isPresent()) {
            DefinitionTransfers.Scope completed = transfers.leave();
            // Даже аварийный выход из catch может передать записи в finally.
            for (CatchClause clause : attempt.getCatchClauses()) {
                includeWrites(clause.getBody(), caught);
            }
            return executeCleanup(attempt.getFinallyBlock().get(), normal, caught, completed.pending());
        }
        return normal;
    }

    private State executeCleanup(BlockStmt cleanup, State normal, State exceptional,
                                 List<DefinitionTransfers.Pending> pending) {
        State incoming = join(normal, exceptional);
        for (DefinitionTransfers.Pending jump : pending) {
            incoming.include(jump.state());
        }
        State end = execute(cleanup, incoming);
        if (end == null) {
            return null;
        }
        // finally может переопределить значение для любого выхода. В остальные
        // пути не должны попасть записи, существовавшие только на этом выходе.
        for (DefinitionTransfers.Pending jump : pending) {
            State continued = end.copy();
            continued.retainNormalExit(jump.state(), cleanup);
            transfers.transfer(jump.jump(), continued);
        }
        if (normal == null) {
            return null;
        }
        end.retainNormalExit(normal, cleanup);
        return end;
    }

    public void includeWrites(BlockStmt body, State state) {
        body.walk(AssignExpr.class, assignment -> {
            if (Nodes.unwrap(assignment.getTarget()) instanceof NameExpr name && tracked.contains(name.getNameAsString())) {
                state.add(name.getNameAsString(), assignment);
            }
        });
        body.walk(UnaryExpr.class, operation -> {
            if (isUpdate(operation) && Nodes.unwrap(operation.getExpression()) instanceof NameExpr name
                    && tracked.contains(name.getNameAsString())) {
                state.add(name.getNameAsString(), operation);
            }
        });
    }

    public static boolean isUpdate(UnaryExpr update) {
        return switch (update.getOperator()) {
            case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
            default -> false;
        };
    }

    // --------------------------------------------------------------------------------------- выражения

    private void visit(Expression expression, State state) {
        if (expression == null || state == null) {
            return;
        }
        if (expression instanceof NameExpr name) {
            record(name, state);
            return;
        }
        if (separateUpdates && expression instanceof MethodReferenceExpr reference
                && reference.getScope().isTypeExpr()) {
            String name = LocalTypes.typeName(reference.getScope().asTypeExpr().getType());
            Set<Node> definitions = state.definitions.get(name);
            if (tracked.contains(name) && definitions != null) {
                reaching.computeIfAbsent(reference, key -> new DefinitionSites()).addAll(definitions);
            }
            return;
        }
        if (expression instanceof AssignExpr assignment) {
            visitAssignment(assignment, state);
            return;
        }
        if (separateUpdates && expression instanceof UnaryExpr update
                && Nodes.unwrap(update.getExpression()) instanceof NameExpr target
                && tracked.contains(target.getNameAsString()) && isUpdate(update)) {
            record(target, state);
            write(state, target.getNameAsString(), update);
            return;
        }
        if (expression instanceof VariableDeclarationExpr declaration) {
            for (VariableDeclarator variable : declaration.getVariables()) {
                variable.getInitializer().ifPresent(initializer -> visit(initializer, state));
                if (tracked.contains(variable.getNameAsString())) {
                    state.define(variable.getNameAsString(), variable);
                }
            }
            return;
        }
        if (expression instanceof ConditionalExpr branch) {
            visit(branch.getCondition(), state);
            Optional<Boolean> known = conditionOf(branch.getCondition());
            if (known.isPresent()) {
                visit(known.get() ? branch.getThenExpr() : branch.getElseExpr(), state);
                return;
            }
            State thenState = state.copy();
            visit(branch.getThenExpr(), thenState);
            State elseState = state.copy();
            visit(branch.getElseExpr(), elseState);
            state.replaceWith(join(thenState, elseState));
            return;
        }
        if (expression instanceof BinaryExpr binary
                && (binary.getOperator() == BinaryExpr.Operator.AND || binary.getOperator() == BinaryExpr.Operator.OR)) {
            visit(binary.getLeft(), state);
            Optional<Boolean> left = conditionOf(binary.getLeft());
            if (left.isPresent()) {
                if (left.get() == (binary.getOperator() == BinaryExpr.Operator.AND)) {
                    visit(binary.getRight(), state);
                }
                return;
            }
            State right = state.copy();
            visit(binary.getRight(), right);
            state.replaceWith(join(state, right));
            return;
        }
        if (expression instanceof LambdaExpr lambda) {
            // Тело выполнится неизвестно когда: видит то, что есть сейчас, а снаружи ничего не меняет
            State inner = state.copy();
            lambda.getParameters().forEach(parameter -> inner.define(parameter.getNameAsString(), parameter));
            transfers.enter(lambda);
            execute(lambda.getBody(), inner);
            transfers.leave();
            return;
        }
        if (expression instanceof ObjectCreationExpr creation) {
            creation.getScope().ifPresent(scope -> visit(scope, state));
            creation.getArguments().forEach(argument -> visit(argument, state));
            return;
        }
        if (expression instanceof SwitchExpr choice) {
            state.replaceWith(executeSwitch(choice, state));
            return;
        }
        for (Node child : expression.getChildNodes()) {
            if (child instanceof Expression inner) {
                visit(inner, state);
            }
        }
    }

    private void visitAssignment(AssignExpr assignment, State state) {
        if (separateUpdates) {
            Expression destination = Nodes.unwrap(assignment.getTarget());
            if (destination instanceof NameExpr target && tracked.contains(target.getNameAsString())) {
                if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                    record(target, state);
                }
                visit(assignment.getValue(), state);
                write(state, target.getNameAsString(), assignment);
            } else {
                // В массиве и у поля получатель и индекс вычисляются до правой части.
                visit(assignment.getTarget(), state);
                visit(assignment.getValue(), state);
            }
            return;
        }
        visit(assignment.getValue(), state);
        if (assignment.getTarget() instanceof NameExpr target && tracked.contains(target.getNameAsString())) {
            if (assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
                state.define(target.getNameAsString(), assignment);
            } else {
                // total += part: новое значение собрано и из прежнего
                record(target, state);
                state.add(target.getNameAsString(), assignment);
            }
            return;
        }
        visit(assignment.getTarget(), state);
    }

    // Чтение переменной: запоминаем, что до него доходит; при нескольких проходах цикла множества объединяются
    private void record(NameExpr usage, State state) {
        String name = usage.getNameAsString();
        Set<Node> definitions = state.definitions.get(name);
        if (!tracked.contains(name) || definitions == null) {
            return;
        }
        reaching.computeIfAbsent(usage, key -> new DefinitionSites()).addAll(definitions);
    }

    private static State join(State left, State right) {
        if (left == null) {
            return right == null ? null : right.copy();
        }
        State joined = left.copy();
        joined.include(right);
        return joined;
    }

    // При большом switch не копируем накопленные определения после каждой ветки.
    private static State joinAll(List<State> paths) {
        if (paths.isEmpty()) {
            return null;
        }
        State result = paths.getFirst().copy();
        for (int index = 1; index < paths.size(); index++) {
            result.include(paths.get(index));
        }
        return result;
    }
}
