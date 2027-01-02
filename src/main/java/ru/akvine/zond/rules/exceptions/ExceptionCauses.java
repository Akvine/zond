package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.CauseOrigins;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.text.SwitchValues;
import ru.akvine.zond.rules.support.BranchConditions;
import ru.akvine.zond.rules.support.MessageArguments;
import ru.akvine.zond.rules.support.ControlFlow;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.LogEvent;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

/** Отдельное состояние ссылок для каждого пути от входа в catch до throw. */
public final class ExceptionCauses {
    private static final Set<String> UNWRAP = Set.of(
            "getCause", "getTargetException", "getUndeclaredThrowable", "getRootCause");
    private static final int MAX_STATES = 4096;
    private static final int MAX_DEPTH = 16;
    private static final Value ORIGINAL = new Value("", null, true);
    public static final Value UNKNOWN = new Value("", null, false);
    public static final Value ABSENT = new Value("null", null, false);
    private static final Value MESSAGE = new Value("String", null, false);
    public static final Value INNER_CAUSE = new Value("Throwable", null, true);

    public record Value(String type, Integer allocation, boolean saved, boolean withoutCause,
                        boolean suppressionDisabled, boolean optionalCause) {
        public Value(String type, Integer allocation, boolean saved, boolean withoutCause, boolean suppressionDisabled) {
            this(type, allocation, saved, withoutCause, suppressionDisabled, false);
        }

        public Value(String type, Integer allocation, boolean saved) {
            this(type, allocation, saved, false, false);
        }

        public Value allocated(Integer id) {
            return new Value(type, id, saved, withoutCause, suppressionDisabled, optionalCause);
        }

        public boolean present() {
            return saved || allocation != null;
        }
    }

    /** Номер объекта локален для одного обработчика. Одинаковые координаты в разных файлах различаются. */
    public int allocation(Node node) {
        return allocations.computeIfAbsent(node, ignored -> allocations.size() + 1);
    }

    /** Известен точный объект, переданный в catch. Исключения из вызовов могут уже иметь cause. */
    public Value caught() {
        if (clause.getParentNode().orElse(null) instanceof TryStmt attempt
                && attempt.getResources().isEmpty() && attempt.getTryBlock().getStatements().size() == 1
                && attempt.getTryBlock().getStatement(0) instanceof ThrowStmt thrown
                && Nodes.unwrap(thrown.getExpression()) instanceof ObjectCreationExpr created
                && hasNoCause(created)) {
            return new Value(created.getType().getNameAsString(), allocation(created), true, true, false);
        }
        return new Value("", allocation(clause.getParameter()), true, false, false);
    }

    public static boolean hasNoCause(ObjectCreationExpr created) {
        return CauseOrigins.emptyAtCreation(created);
    }

    public record Escape(ControlFlow.Block origin, Value thrown) {
        public boolean losesCause() {
            return !thrown.saved() && thrown.allocation() != null;
        }

        public Escape afterAliasUpdates(Map<String, Value> bindings) {
            if (losesCause()) {
                for (Value value : bindings.values()) {
                    if (value.saved() && thrown.allocation().equals(value.allocation())) {
                        return new Escape(origin, value);
                    }
                }
            }
            return this;
        }
    }

    public record Path(ControlFlow.Block block, Map<String, Value> bindings, Escape escape, ControlFlow.Block log,
                       Map<Integer, ControlFlow.Block> intercepted, BranchConditions.Path conditions) {
    }

    private final Map<Node, Integer> allocations = new IdentityHashMap<>();
    private final CauseSources sources = new CauseSources(this);
    private final ExceptionLogPaths logPaths;
    private CallFrame frame;

    private final Map<ThrowStmt, String> lost = new IdentityHashMap<>();
    private final Set<MethodDeclaration> activeFactories = Collections.newSetFromMap(new IdentityHashMap<>());
    private final CatchClause clause;
    private int factoryCalls;
    private MethodCallExpr rethrown;
    private TraceCoverage coverage;
    private Set<MethodCallExpr> handledLocally = Set.of();

    public record LoggedFailure(MethodCallExpr site, boolean alsoHandledHere) {}

    public ExceptionCauses(CatchClause clause) {
        this.clause = clause;
        this.frame = new CallFrame(new ArgumentFacts(), new LocalDefinitions(clause), null, null, null);
        this.logPaths = new ExceptionLogPaths(clause, frame);
    }

    // Для широкого catch учитываем только безусловную передачу результата или запись стека.
    // При встрече развилки не переносим факты о псевдонимах за неё.
    public boolean returnsOrLogsFailure() {
        Map<String, Value> bindings = new HashMap<>();
        bindings.put(clause.getParameter().getNameAsString(), caught());
        for (Statement statement : clause.getBody().getStatements()) {
            if (statement instanceof ReturnStmt result) {
                return result.getExpression().map(expression -> value(expression, bindings).saved()).orElse(false);
            }
            if (!(statement instanceof ExpressionStmt step)) {
                break;
            }
            Expression expression = step.getExpression();
            if (record(expression, bindings, MAX_DEPTH) || logsStackTrace(expression, bindings)) {
                return true;
            }
            if (expression instanceof MethodCallExpr call && call.getNameAsString().equals("printStackTrace")
                    && call.getScope().map(scope -> value(scope, bindings).saved()).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    public Map<ThrowStmt, String> analyze() {
        return traverse(false);
    }

    public List<MethodCallExpr> incompleteLogs() {
        coverage = new TraceCoverage();
        try {
            traverse(false);
            return coverage.uncovered();
        } finally {
            coverage = null;
        }
    }

    /** На одном пути стек записан в журнал и сохранился при выходе из catch. */
    public Optional<MethodCallExpr> logBeforeRethrow() {
        return loggedFailure().map(LoggedFailure::site);
    }

    public Optional<LoggedFailure> loggedFailure() {
        traverse(true);
        return Optional.ofNullable(rethrown).map(site -> new LoggedFailure(site, handledLocally.contains(site)));
    }

    /** Отдельная ветвь только для непроверенного getCause() у обычного исключения. */
    public Map<ThrowStmt, String> assumingEmptyCause() {
        if (clause.getBody().findFirst(MethodCallExpr.class, CauseOrigins::readsCause).isEmpty()
                || !CauseOrigins.mayBeEmpty(clause)) {
            return Map.of();
        }
        Value initial = caught();
        return initial.withoutCause() ? Map.of() : traverse(false, new Value(
                initial.type(), initial.allocation(), true, true, initial.suppressionDisabled()));
    }

    private Map<ThrowStmt, String> traverse(boolean trackLogs) {
        return traverse(trackLogs, caught());
    }

    private Map<ThrowStmt, String> traverse(boolean trackLogs, Value initial) {
        lost.clear();
        rethrown = null;
        handledLocally = trackLogs ? Collections.newSetFromMap(new IdentityHashMap<>()) : Set.of();
        factoryCalls = 0;
        ControlFlow flow = new ControlFlow(clause.getBody());
        if (!flow.complete()) {
            AnalysisRun.limit(clause, "Неполный граф обработчика исключений");
            // При усечении графа может исчезнуть присваивание причины перед throw.
            return Map.of();
        }
        ArrayDeque<Path> pending = new ArrayDeque<>();
        Path entry = new Path(flow.entry(), Map.of(clause.getParameter().getNameAsString(), initial),
                null, null, Map.of(), BranchConditions.Path.ANY);
        pending.add(entry);
        Set<Path> seen = new HashSet<>();
        seen.add(entry);
        while (!pending.isEmpty()) {
            Path path = pending.removeFirst();
            Escape escape = path.escape();
            Map<Integer, ControlFlow.Block> intercepted = path.intercepted();
            ControlFlow.Block log = path.log();
            if (path.block() == flow.exit()) {
                if (coverage != null) {
                    coverage.exit(path);
                    continue;
                }
                // Только при выходе из catch известно, не заменил ли finally исключение и сохранилась ли причина.
                if (trackLogs && log != null) {
                    MethodCallExpr site = Nodes.unwrap((Expression) log.node()).asMethodCallExpr();
                    if (escape == null) {
                        handledLocally.add(site);
                    } else if (rethrown == null && escape.thrown().saved()) {
                        rethrown = site;
                    }
                    if (rethrown != null && handledLocally.contains(rethrown)) {
                        return lost;
                    }
                }
                if (escape != null && log == null && escape.losesCause()) {
                    lost.putIfAbsent((ThrowStmt) escape.origin().node(), escape.thrown().type());
                }
                continue;
            }
            Node node = path.block().node();
            Map<String, Value> values = new HashMap<>(path.bindings());
            if (node instanceof ThrowStmt exit) {
                Value thrown = value(exit.getExpression(), values);
                ControlFlow.Block source = exit.findAncestor(CatchClause.class).orElse(null) == clause
                        ? path.block() : thrown.allocation() == null ? null : intercepted.get(thrown.allocation());
                escape = source == null ? null : new Escape(source, thrown);
            } else if (node instanceof Parameter parameter && parameter.getParentNode().orElse(null) instanceof CatchClause handler) {
                // Вложенный catch перехватил исключение, которое ещё не покинуло внешний обработчик.
                if (escape != null && handler.getParentNode().orElse(null) instanceof TryStmt attempt
                        && Nodes.isInside(escape.origin().node(), attempt.getTryBlock())) {
                    if (escape.thrown().allocation() != null) {
                        Map<Integer, ControlFlow.Block> caughtAgain = new HashMap<>(intercepted);
                        caughtAgain.put(escape.thrown().allocation(), escape.origin());
                        intercepted = Map.copyOf(caughtAgain);
                    }
                    values.put(parameter.getNameAsString(), escape.thrown());
                    escape = null;
                } else {
                    values.remove(parameter.getNameAsString());
                }
            } else if (node instanceof ReturnStmt || escape != null && leavesFinally(node, escape)) {
                escape = null;
                if (coverage != null && node instanceof ReturnStmt returned && returned.getExpression().isPresent()) {
                    Value result = value(returned.getExpression().get(), values);
                    if (result.saved()) {
                        escape = new Escape(path.block(), result);
                    }
                }
            } else if (node instanceof Expression step) {
                if (coverage != null && observesFailure(path, step, values)) {
                    continue;
                }
                if (record(step, values, MAX_DEPTH, logPaths.messages(path.conditions()), trackLogs)
                        || trackLogs && logsStackTrace(step, values)) {
                    // Для поиска потери причины достаточно записи стека. Для jr:191 нужно
                    // дойти до реального выхода и проверить именно выбрасываемый объект.
                    if (!trackLogs) {
                        continue;
                    }
                    if (log == null && ExceptionLog.enabled(Nodes.unwrap(step).asMethodCallExpr())) {
                        log = path.block();
                    }
                }
                if (escape != null) {
                    escape = escape.afterAliasUpdates(values);
                }
            }
            Map<String, Value> snapshot = Map.copyOf(values);
            if (node instanceof MethodCallExpr call && call.getParentNode().orElse(null) instanceof ExpressionStmt) {
                snapshot = CauseChecks.afterCall(call, snapshot);
                if (snapshot == null) {
                    continue;
                }
            }
            List<ControlFlow.Block> outgoing = path.block().next();
            for (int i = 0; i < outgoing.size(); i++) {
                Map<String, Value> bindings = outgoing.size() == 2 ? refineCause(node, snapshot, i == 0) : snapshot;
                if (bindings == null) {
                    continue;
                }
                List<BranchConditions.Path> choices = outgoing.size() == 2
                        ? logPaths.follow(path.conditions(), node, i == 0) : List.of(path.conditions());
                for (BranchConditions.Path choice : choices) {
                    Path next = new Path(outgoing.get(i), bindings, escape, log, intercepted, choice);
                    if (coverage != null) {
                        coverage.connect(path, next);
                    }
                    if (seen.add(next)) {
                        if (seen.size() > MAX_STATES) {
                            AnalysisRun.limit(clause, "Лимит путей обработчика исключений");
                            return lost;
                        }
                        pending.addLast(next);
                    }
                }
            }
        }
        return lost;
    }

    /** Условие самого обработчика уточняет cause и для исключений из внешнего кода. */
    public static Map<String, Value> refineCause(Node node, Map<String, Value> bindings, boolean whenTrue) {
        if (node instanceof Expression test && (test.getParentNode().orElse(null) instanceof IfStmt
                || test.getParentNode().orElse(null) instanceof ConditionalExpr)) {
            return CauseChecks.branch(test, bindings, whenTrue);
        }
        return bindings;
    }

    public boolean leavesFinally(Node node, Escape escape) {
        if (!(node instanceof BreakStmt || node instanceof ContinueStmt)) {
            return false;
        }
        for (Node cursor = node; cursor != null && cursor != clause; cursor = cursor.getParentNode().orElse(null)) {
            if (cursor instanceof BlockStmt block && block.getParentNode().orElse(null) instanceof TryStmt attempt
                    && attempt.getFinallyBlock().orElse(null) == block && Nodes.isInside(escape.origin().node(), attempt)) {
                return true;
            }
            if (cursor instanceof ForStmt || cursor instanceof ForEachStmt || cursor instanceof WhileStmt
                    || cursor instanceof DoStmt || node instanceof BreakStmt && cursor instanceof SwitchStmt) {
                return false;
            }
        }
        return false;
    }

    public boolean observesFailure(Path path, Expression step, Map<String, Value> values) {
        if (!(Nodes.unwrap(step) instanceof MethodCallExpr call)) {
            return false;
        }
        LogBindings log = LogBindings.of(call, logPaths.messages(path.conditions())).orElse(null);
        if (log != null) {
            if (!log.enabled()) {
                return false;
            }
            boolean covered = log.slf4j();
            for (LogBindings branch : log.choices()) {
                if (ExceptionLog.preserves(branch, arg -> fullCause(arg, values, MAX_DEPTH))) {
                    continue;
                }
                covered = false;
                if (branch.rendered().stream().map(LogBindings.Field::value)
                        .anyMatch(argument -> describes(argument, values, MAX_DEPTH))) {
                    coverage.message(path, call);
                }
            }
            return covered;
        }
        if (call.getNameAsString().equals("printStackTrace") && call.getScope().filter(scope ->
                fullCause(scope, values, MAX_DEPTH)).isPresent()) {
            return true;
        }
        if (call.getNameAsString().equals("initCause") || call.getNameAsString().equals("addSuppressed")
                || call.getArguments().stream().noneMatch(argument -> fullCause(argument, values, MAX_DEPTH))
                || LogEvent.prepares(call)) {
            return false;
        }
        // Передача сбоя обработчику и простое получение его описания имеют разные последствия.
        return value(call, values) != MESSAGE;
    }

    public boolean fullCause(Expression input, Map<String, Value> values, int depth) {
        Value result = value(input, values, depth);
        return result.saved() && result != INNER_CAUSE;
    }

    public boolean describes(Expression input, Map<String, Value> values, int depth) {
        Value candidate = value(input, values, depth);
        return candidate == MESSAGE || candidate.saved() && candidate != INNER_CAUSE;
    }

    public boolean logsStackTrace(Expression step, Map<String, Value> values) {
        return ExceptionLog.frames(step, expression -> value(expression, values).saved());
    }

    public boolean record(Expression expression, Map<String, Value> values, int depth) {
        return record(expression, values, depth, MessageArguments.LOCAL, false);
    }

    public boolean record(Expression expression, Map<String, Value> values, int depth, MessageArguments context,
                          boolean repeats) {
        Expression step = Nodes.unwrap(expression);
        if (step instanceof VariableDeclarationExpr declaration) {
            for (VariableDeclarator variable : declaration.getVariables()) {
                Value assigned = variable.getInitializer().map(init -> value(init, values, depth)).orElse(UNKNOWN);
                bind(values, variable.getNameAsString(), assigned);
            }
        } else if (step instanceof AssignExpr assignment && assignment.getTarget().isNameExpr()) {
            bind(values, assignment.getTarget().asNameExpr().getNameAsString(), value(assignment.getValue(), values, depth));
        } else if (step instanceof MethodCallExpr call) {
            LogBindings log = LogBindings.of(call, context).orElse(null);
            if (log != null && coverage == null) {
                return ExceptionLog.records(log, arg -> fullCause(arg, values, depth), repeats);
            }
            if (call.getNameAsString().equals("initCause") || call.getNameAsString().equals("addSuppressed")) {
                attach(call, values, depth);
            } else if (log == null && depth > 0) {
                if (call.getNameAsString().equals("accept") || call.getNameAsString().equals("apply")
                        || call.getNameAsString().equals("run")) {
                    sources.method(call, values, frame, depth);
                } else if (!call.getArguments().isEmpty() && call.getArguments().stream()
                        .map(Nodes::unwrap).anyMatch(arg -> arg.isNameExpr() && values.containsKey(arg.asNameExpr().getNameAsString()))) {
                    factory(call, values, depth - 1, true);
                }
            }
        }
        return false;
    }

    public static void bind(Map<String, Value> values, String name, Value value) {
        if (value == UNKNOWN) {
            values.remove(name);
        } else {
            values.put(name, value);
        }
    }

    public Value attach(MethodCallExpr call, Map<String, Value> values, int depth) {
        String name = call.getNameAsString();
        if ((!name.equals("initCause") && !name.equals("addSuppressed"))
                || call.getArguments().size() != 1 || call.getScope().isEmpty()) {
            return UNKNOWN;
        }
        Value receiver = value(call.getScope().get(), values, depth - 1);
        Value linked = value(call.getArgument(0), values, depth - 1);
        return attach(name, receiver, linked, values);
    }

    public Value attach(String name, Value receiver, Value linked, Map<String, Value> values) {
        if (receiver.allocation() == null || name.equals("addSuppressed") && receiver.suppressionDisabled()) {
            return receiver;
        }
        boolean absent = name.equals("addSuppressed") ? receiver.withoutCause() : linked == ABSENT;
        Value saved = new Value(receiver.type(), receiver.allocation(), receiver.saved() || linked.saved(), absent,
                receiver.suppressionDisabled());
        values.replaceAll((key, prior) -> receiver.allocation().equals(prior.allocation()) ? saved : prior);
        return saved;
    }

    public Value value(Expression expression, Map<String, Value> values) {
        return value(expression, values, MAX_DEPTH);
    }

    public Value value(Expression expression, Map<String, Value> values, int depth) {
        if (depth <= 0) {
            return UNKNOWN;
        }
        Expression actual = Nodes.unwrap(expression);
        if (coverage != null && ExceptionText.carries(actual, input -> describes(input, values, depth - 1))) {
            return MESSAGE;
        }
        if (actual.isNullLiteralExpr()) {
            return ABSENT;
        }
        if (actual.isTypeExpr() && actual.getParentNode().orElse(null) instanceof MethodReferenceExpr reference) {
            return values.getOrDefault(MethodReferences.receiverName(reference), UNKNOWN);
        }
        if (actual.isNameExpr()) {
            return values.getOrDefault(actual.asNameExpr().getNameAsString(), UNKNOWN);
        }
        if (actual.isCastExpr()) {
            return value(actual.asCastExpr().getExpression(), values, depth - 1);
        }
        if (actual instanceof AssignExpr assignment && assignment.getTarget().isNameExpr()) {
            Value assigned = value(assignment.getValue(), values, depth - 1);
            bind(values, assignment.getTarget().asNameExpr().getNameAsString(), assigned);
            return assigned;
        }
        if (actual instanceof ConditionalExpr choice) {
            return conditional(choice, values, depth);
        }
        if (actual instanceof SwitchExpr selection) {
            List<Expression> choices = SwitchValues.results(selection, frame.facts());
            return choices.size() == 1 ? value(choices.getFirst(), values, depth - 1) : UNKNOWN;
        }
        if (actual.isArrayAccessExpr()) {
            return sources.element(actual, values, frame, depth);
        }
        if (actual instanceof ObjectCreationExpr created) {
            List<Value> arguments = created.getArguments().stream()
                    .map(arg -> value(arg, values, depth - 1)).toList();
            boolean saved = arguments.stream().anyMatch(argument -> argument.saved()
                    && (coverage == null || argument != INNER_CAUSE));
            ExceptionConstructors.Result result = new ExceptionConstructors().inspect(created, arguments, frame.facts());
            boolean kept = saved && result.link() != ExceptionConstructors.Link.LOST
                    || sources.initializes(created, values, depth);
            return new Value(created.getType().getNameAsString(), allocation(created), kept, hasNoCause(created),
                    result.suppressionDisabled());
        }
        if (actual instanceof MethodCallExpr call) {
            String name = call.getNameAsString();
            if (UNWRAP.contains(name)) {
                Value owner = call.getScope().map(scope -> value(scope, values, depth - 1)).orElse(UNKNOWN);
                if (name.equals("getCause") && owner.withoutCause()) {
                    return ABSENT;
                }
                boolean fromCause = owner.saved()
                        || call.getArguments().stream().anyMatch(arg -> value(arg, values, depth - 1).saved());
                if (!fromCause) {
                    return UNKNOWN;
                }
                return name.equals("getCause") ? INNER_CAUSE : ORIGINAL;
            }
            if (name.equals("initCause")) {
                return attach(call, values, depth);
            }
            Value transferred = sources.method(call, values, frame, depth);
            return transferred != null ? transferred : factory(call, values, depth);
        }
        return UNKNOWN;
    }

    public Value conditional(ConditionalExpr choice, Map<String, Value> values, int depth) {
        Expression condition = Nodes.unwrap(choice.getCondition());
        Map<String, Value> positive = CauseChecks.branch(condition, values, true);
        Map<String, Value> negative = CauseChecks.branch(condition, values, false);
        Optional<Object> known = frame.facts().constant(condition);
        if (positive == null || known.filter(Boolean.FALSE::equals).isPresent()) {
            return negative == null ? UNKNOWN : value(choice.getElseExpr(), new HashMap<>(negative), depth - 1);
        }
        Map<String, Value> thenValues = new HashMap<>(positive);
        if (condition instanceof InstanceOfExpr test && test.getPattern().orElse(null) instanceof TypePatternExpr alias
                && !thenValues.containsKey(alias.getNameAsString())) {
            bind(thenValues, alias.getNameAsString(), value(test.getExpression(), values, depth - 1));
        }
        Value left = value(choice.getThenExpr(), thenValues, depth - 1);
        if (negative == null || known.filter(Boolean.TRUE::equals).isPresent()) {
            return left;
        }
        Value right = value(choice.getElseExpr(), new HashMap<>(negative), depth - 1);
        if (left.equals(right)) {
            return left;
        }
        if (left.saved() && right.saved()) {
            return left == INNER_CAUSE || right == INNER_CAUSE ? INNER_CAUSE : ORIGINAL;
        }
        if ((left == ABSENT && right.saved()) || (right == ABSENT && left.saved())) {
            // Отдельное значение на каждое присваивание. Успешная проверка восстановит связь
            // с исходной ошибкой только у этого результата и его псевдонимов.
            return new Value("Throwable", null, false, false, false, true);
        }
        if (left == MESSAGE || right == MESSAGE) {
            return MESSAGE;
        }
        if (!left.saved() && left.allocation() != null && (right.saved() || right.allocation() != null)) {
            return left;
        }
        return left.saved() && right.allocation() != null ? right : UNKNOWN;
    }

    public MethodDeclaration factoryDeclaration(MethodCallExpr call) {
        if (call.getParentNode().orElse(null) instanceof ThrowStmt) {
            MethodDeclaration imported = Types.declaration(call).filter(MethodDeclaration::isStatic).orElse(null);
            if (imported != null) {
                return imported;
            }
        }
        TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        if (call.getScope().isPresent() && !call.getScope().get().isThisExpr()) {
            Expression scope = call.getScope().get();
            if (!scope.isNameExpr()) {
                return null;
            }
            String type = LocalTypes.typeOf(scope).orElse(scope.asNameExpr().getNameAsString());
            owner = ProjectDeclarations.of(call).find(type, call).orElseGet(() -> localType(call, type));
        }
        if (owner == null) {
            return null;
        }
        List<MethodDeclaration> methods = owner.getMethodsByName(call.getNameAsString()).stream()
                .filter(method -> method.getParameters().size() == call.getArguments().size()).toList();
        if (methods.isEmpty() && call.getScope().isEmpty() && call.getParentNode().orElse(null) instanceof ThrowStmt
                && !Types.isLibraryCall(call)) {
            return importedFactory(call);
        }
        return MethodCalls.selectOverload(call, methods).orElse(null);
    }

    /** При неполном classpath общий параметр throws T может помешать разрешению перегрузки. */
    private MethodDeclaration importedFactory(MethodCallExpr call) {
        String name = call.getNameAsString();
        List<String> imports = call.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream())
                .filter(item -> item.isStatic() && !item.isAsterisk() && item.getName().getIdentifier().equals(name))
                .flatMap(item -> item.getName().getQualifier().stream()).map(qualifier -> qualifier.asString())
                .distinct().toList();
        if (imports.size() != 1) {
            return null;
        }
        TypeDeclaration<?> declaration = ProjectDeclarations.of(call).find(imports.getFirst(), call).orElse(null);
        if (declaration == null) {
            return null;
        }
        List<MethodDeclaration> candidates = declaration.getMethodsByName(name).stream()
                .filter(MethodDeclaration::isStatic)
                .filter(method -> method.getParameters().size() == call.getArguments().size()).toList();
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    /** Подставляет аргументы только на пути, для которого известны все выполненные операции. */
    public Value factory(MethodCallExpr call, Map<String, Value> values, int depth) {
        return factory(call, values, depth, false);
    }

    public Value factory(MethodCallExpr call, Map<String, Value> values, int depth, boolean effectsOnly) {
        if (depth <= 0) {
            return UNKNOWN;
        }
        return factoryAt(call, factoryDeclaration(call), values, depth, effectsOnly);
    }

    public Value factoryAt(MethodCallExpr call, MethodDeclaration method, Map<String, Value> values, int depth,
                           boolean effectsOnly) {
        if (method == null || method.getParameters().size() != call.getArguments().size()
                || method.getParameters().stream().anyMatch(Parameter::isVarArgs)
                || method.getBody().isEmpty() || depth <= 0 || effectsOnly && !CallFrame.fixed(method)) {
            return UNKNOWN;
        }
        if (!activeFactories.add(method)) {
            return UNKNOWN;
        }
        CallFrame caller = frame;
        try {
            if (++factoryCalls > MAX_STATES) {
                if (factoryCalls == MAX_STATES + 1) {
                    AnalysisRun.limit(clause, "Лимит вызовов фабрик исключений");
                }
                return UNKNOWN;
            }
            CallFrame nested = caller.enter(call, method);
            ExceptionFactoryBody body = ExceptionFactoryBody.select(method, nested.facts());
            if (body == null || !effectsOnly && body.result() == null
                    || body.thrown() && (!(call.getParentNode().orElse(null) instanceof ThrowStmt)
                    || !CallFrame.fixed(method))) {
                return UNKNOWN;
            }
            Map<String, Value> locals = new HashMap<>();
            for (int i = 0; i < method.getParameters().size(); i++) {
                locals.put(method.getParameter(i).getNameAsString(), value(call.getArgument(i), values, depth - 1));
            }
            frame = nested;
            for (Expression step : body.operations()) {
                if (record(step, locals, depth - 1)) {
                    return UNKNOWN;
                }
            }
            Value wrapped = body.result() == null ? UNKNOWN : value(body.result(), locals, depth - 1);
            propagate(locals, values);
            return returned(wrapped, values, call);
        } finally {
            frame = caller;
            activeFactories.remove(method);
        }
    }

    public static void propagate(Map<String, Value> local, Map<String, Value> caller) {
        for (Value updated : local.values()) {
            if (updated.allocation() != null && updated.saved()) {
                caller.replaceAll((key, prior) -> updated.allocation().equals(prior.allocation()) ? updated : prior);
            }
        }
    }

    public Value returned(Value value, Map<String, Value> bindings, MethodCallExpr call) {
        if (value.allocation() == null || bindings.values().stream()
                .anyMatch(existing -> value.allocation().equals(existing.allocation()))) {
            return value;
        }
        return value.allocated(allocation(call));
    }

    public static boolean isFactoryStep(Expression step) {
        if (step instanceof MethodCallExpr call) {
            return call.getNameAsString().equals("initCause") || call.getNameAsString().equals("addSuppressed")
                    || !call.getArguments().isEmpty() && CallFrame.target(call) != null;
        }
        return step instanceof VariableDeclarationExpr
                || step instanceof AssignExpr assignment && assignment.getTarget().isNameExpr();
    }

    public TypeDeclaration<?> localType(Node site, String name) {
        for (Node node = site; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof TypeDeclaration<?> owner) {
                if (owner.getNameAsString().equals(name)) {
                    return owner;
                }
                for (Node member : owner.getMembers()) {
                    if (member instanceof TypeDeclaration<?> type && type.getNameAsString().equals(name)) {
                        return type;
                    }
                }
            }
        }
        return site.findCompilationUnit().flatMap(unit -> unit.getTypes().stream()
                .filter(type -> type.getNameAsString().equals(name)).findFirst()).orElse(null);
    }
}
