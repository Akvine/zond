package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.LiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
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
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.ast.stmt.YieldStmt;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.flow.SmtBackend.Proof;
import ru.akvine.zond.rules.flow.SmtBackend.Verdict;
import ru.akvine.zond.rules.flow.ArrayContents.Element;
import ru.akvine.zond.rules.flow.SmtFormula.Fact;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.EmptyPredicates;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalFailures;
import ru.akvine.zond.rules.support.RandomDraw;
import ru.akvine.zond.rules.support.Types;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.THIS;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.LENGTH;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.isStaticStyle;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.simpleReceiver;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.receiverOf;
import static ru.akvine.zond.rules.flow.FlowObservations.IS_PRESENT_CALL;
import static ru.akvine.zond.rules.flow.FlowObservations.SIZE_CALL;
import static ru.akvine.zond.rules.flow.FlowObservations.learnSize;
import static ru.akvine.zond.rules.flow.FlowObservations.learnPresence;
import static ru.akvine.zond.rules.flow.FlowInitialValues.BOOLEAN_TYPE;
import static ru.akvine.zond.rules.flow.FlowInitialValues.INTEGRAL_TYPES;
import static ru.akvine.zond.rules.flow.FlowInitialValues.describeFields;
import static ru.akvine.zond.rules.flow.FlowInitialValues.declaredType;
import static ru.akvine.zond.rules.flow.FlowInitialValues.typedUnknown;
import static ru.akvine.zond.rules.flow.FlowInitialValues.literalValue;
import static ru.akvine.zond.rules.flow.FlowRangeRefinement.negate;
import static ru.akvine.zond.rules.flow.FlowRangeRefinement.narrow;
import static ru.akvine.zond.rules.flow.FlowLibraryCalls.MATH_TYPES;

/**
 * Исполняет тело метода не на настоящих значениях, а на том, что о них известно: null или не null, в каком
 * диапазоне число. На развилке (if, switch, тернарный оператор) каждая ветка исполняется со своим уточненным
 * состоянием, после нее состояния сливаются. Для Java, где нет goto, такой обход по структуре кода равнозначен
 * обходу графа потока управления.
 * <p>
 * Цикл проходится несколько раз, пока состояние в начале итерации не перестанет меняться: с ним и проверяются
 * тело цикла и код после него. Вместе с локальными переменными отслеживаются поля своего объекта.
 */
public final class FlowInterpreter {
    // Разбор чужих данных: parseObject, readValue, fromJson, deserialize
    private static final Pattern INPUT_PARSING =
            Pattern.compile("(parse|read|from|deserialize|decode|unmarshal)[A-Z].*|parse|deserialize");

    private static final String IS_NULL = "isNull";
    private static final String NON_NULL = "nonNull";
    private static final Set<String> EQUALS_METHODS = Set.of("equals", "equalsIgnoreCase", "contentEquals");
    // value.isEmpty(), StringUtils.isBlank(value), Strings.isNullOrEmpty(value)
    private static final Set<String> EMPTINESS_CHECKS = Set.of("isEmpty", "isBlank", "isNullOrEmpty");
    private static final Set<BinaryExpr.Operator> CHECK_OPERATORS = Set.of(
            BinaryExpr.Operator.AND,
            BinaryExpr.Operator.OR,
            BinaryExpr.Operator.EQUALS,
            BinaryExpr.Operator.NOT_EQUALS,
            BinaryExpr.Operator.LESS,
            BinaryExpr.Operator.LESS_EQUALS,
            BinaryExpr.Operator.GREATER,
            BinaryExpr.Operator.GREATER_EQUALS);
    // assertFalse(x == null), assertEquals(a != null, b), checkNotNull(...): условие в аргументе значит другое
    private static final Pattern ASSERTION_OF_OTHER_KIND =
            Pattern.compile("False|Not|Equal|Same|Null|Throw|That|Timeout|Unless|Fail|Empty|Blank");
    private static final Set<String> NULL_POINTER = Set.of("NullPointerException");
    private static final String PEEK = "peek";
    // Вызовы, после которых тот же метод вернет другое значение: iterator.next(), queue.poll(), reader.readLine()
    private static final Pattern ADVANCING_CALL = Pattern.compile(
            "(next|poll|pop|read|take|remove|pull|advance|skip|generate|random|increment|decrement|getAnd|peek)\\w*"
                    + "|\\w+AndGet");
    private static final String IS_EMPTY = "isEmpty";
    private static final String IS_PRESENT = "isPresent";
    private static final String SIZE = "size";
    private static final String CLEAR = "clear";
    private static final String SETTER_PREFIX = "set";
    private static final String OPTIONAL = "Optional";
    private static final String OPTIONAL_EMPTY = "empty";
    private static final String OPTIONAL_OF = "of";
    public static final Set<String> OPTIONAL_ACCESS = Set.of("get", "orElseThrow", "getAsInt", "getAsLong", "getAsDouble");
    private static final String CHECKED_FOR_NULL = "значение проверено на null";
    // Столько проходов по телу цикла хватает, чтобы состояние в его начале перестало меняться
    private static final int MAX_LOOP_PASSES = 6;

    /**
     * Откуда интерпретатор узнает о вызываемых методах
     */
    public interface Host {
        public Optional<FlowSummary> summaryOf(MethodCallExpr call);

        public default FlowValue supplierResult(MethodCallExpr call) {
            return null;
        }

        public default boolean requiredDataSource(MethodCallExpr getter) {
            return false;
        }

        public default FlowFields initialFields(TypeDeclaration<?> owner) {
            return describeFields(owner);
        }

        /** Одна реализация для всех путей. Подстановка зависит только от графа проекта. */
        public default MethodDeclaration accessorTarget(MethodCallExpr call) {
            return null;
        }

        public default Optional<ClassOrInterfaceDeclaration> builderOwner(String name) {
            return Optional.empty();
        }

        public default Optional<ClassOrInterfaceDeclaration> dto(String name) {
            return Optional.empty();
        }

        public default GeneratedMapping mapping(String owner, String name) {
            return null;
        }

        public default Optional<FieldDeclaration> field(String type, String property) {
            return Optional.empty();
        }

        public default Map<String, Integer> constructorFields(ObjectCreationExpr creation) {
            return Map.of();
        }

        public default boolean hasDirectCaller(MethodDeclaration method) {
            return false;
        }

        public default boolean asyncBoundary(MethodCallExpr site, FlowState state) {
            return false;
        }

        public default Optional<FlowSummary> summaryOf(MethodCallExpr call, FlowState state) {
            return summaryOf(call);
        }

        public default Optional<FlowAnalysis.Specialization> specialize(
                MethodCallExpr call,
                FlowSummary base,
                List<FlowValue> arguments,
                FlowState state,
                Function<Expression, SmtFormula.Term> expression) {
            return Optional.empty();
        }
    }

    /**
     * Состояния после условия: когда оно истинно и когда ложно. null - такой исход невозможен
     */
    public record Branches(FlowState whenTrue, FlowState whenFalse) {

        public Branches swapped() {
            return new Branches(whenFalse, whenTrue);
        }
    }

    /**
     * Выход из цикла или switch по break: состояние в этот момент и метка, если она есть
     */
    private record Break(String label, FlowState state) {}

    private final Host host;
    private final boolean reporting;
    private final FlowExpressionText expressionText = new FlowExpressionText();
    private final SmtSession smt;
    private final SmtFormula formulas = new SmtFormula();
    private final ExpressionValues<MethodCallExpr, SmtFormula.Comparison> callPredicates = new ExpressionValues<>();

    private final ArrayContents arrays = new ArrayContents();
    private final ArrayOperations arrayOperations = new ArrayOperations(arrays);
    private final ExpressionValues<ArrayAccessExpr, String> indexes = new ExpressionValues<>();
    private SymbolicSummary symbolicReturn;
    private BytecodeContracts bytecode;
    private CallableDeclaration<?> currentMethod;
    private CallContext context;
    private final List<FlowAnalysis.Finding> findings = new ArrayList<>();

    private final List<Break> breaks = new ArrayList<>();
    private final List<Break> continues = new ArrayList<>();
    // Поля своего класса: что известно о каждом на входе в метод. К этому же значению поле возвращается
    // после вызова, который мог его изменить
    private FlowFields fields = FlowFields.EMPTY;
    private boolean mutatesFields;
    // Пробные проходы по телу цикла: находки в них не записываются
    private int silent;
    private final Set<Integer> dereferencedParams = new HashSet<>();
    private final List<String> parameterNames = new ArrayList<>();
    // Переменные, объявленные с примитивным типом: Integer, в отличие от int, может стать null
    private final Map<String, String> declaredTypes = new HashMap<>();
    private final ResourceFlow resources = new ResourceFlow(declaredTypes);
    private final Map<String, String> primitiveTypes = new HashMap<>();
    private String returnType = "";
    private FlowValue returned;
    private FlowState exitState;
    private ExceptionPaths exceptions;
    private final ExceptionPaths escaping = new ExceptionPaths();
    private Sequence returnedSequence;
    private final ExpressionValues<Expression, Map<String, FlowValue>> constructed = new ExpressionValues<>();
    private final HttpBodyReads httpBodies = new HttpBodyReads(constructed);
    private BlockStmt methodBody;
    private LocalDefinitions randomInputs;
    private FlowAccesses accesses;
    private BranchCorrelations correlations;
    private FlowRangeRefinement ranges;
    private FlowState trueExit;
    private FlowState falseExit;
    private int mappingDepth;

    private record Builder(ClassOrInterfaceDeclaration owner, Map<String, FlowValue> fields, boolean built) {}

    private final ExpressionValues<Expression, Builder> builders = new ExpressionValues<>();
    private final ExpressionValues<Expression, Sequence> sequences = new ExpressionValues<>();
    private final ExpressionValues<MethodCallExpr, FlowSummary> lastSummaries = new ExpressionValues<>();

    // Глубина вложенности в ветки: обращение к параметру в ветке выполняется не при каждом вызове метода
    private int conditionDepth;
    private int lambdaDepth;
    // Внутри assert условие - это утверждение, а не проверка: сообщать, что оно всегда истинно, не нужно
    private int quietConditions;
    // Только что вызван метод, который не возвращает управление
    private boolean terminated;
    private boolean exitDependsOnArguments;
    // Метод уже мог завершиться в одной из веток (if (a == null) return;): все, что ниже, выполняется не всегда
    private boolean exitedEarly;
    private boolean unreachableReported;
    // Исходы условия, вычисленного последним: нужны, когда его результат кладут в булеву переменную
    private Branches lastCondition;
    private String deathReason = "";

    public FlowInterpreter(Host host, boolean reporting) {
        this(host, reporting, null);
    }

    public FlowInterpreter(Host host, boolean reporting, SmtSession smt) {
        this.smt = smt;
        this.host = host;
        this.reporting = reporting;
    }

    public List<FlowAnalysis.Finding> findings() {
        return findings;
    }

    /**
     * @param overrides значения параметров, заданные заранее: так проверяется, что вернет метод, получив null
     */
    public FlowSummary run(CallableDeclaration<?> callable, Map<Integer, FlowValue> overrides) {
        return run(callable, overrides, null);
    }

    /**
     * @param context сведения о конкретном вызове либо null для общего разбора
     */
    public FlowSummary run(CallableDeclaration<?> callable, Map<Integer, FlowValue> overrides, CallContext context) {
        this.context = context;
        this.currentMethod = callable;
        this.bytecode = callable.findCompilationUnit()
                .filter(u -> u.containsData(BytecodeContracts.KEY))
                .map(u -> u.getData(BytecodeContracts.KEY))
                .orElse(null);
        Optional<BlockStmt> body = callable instanceof MethodDeclaration method
                ? method.getBody()
                : Optional.of(((ConstructorDeclaration) callable).getBody());
        if (body.isEmpty()) {
            return FlowSummary.unknown();
        }

        FlowState state = new FlowState(host::accessorTarget);
        boolean validated = false;
        if (callable instanceof MethodDeclaration method) {
            returnType = method.getType().asString();
            validated = ValidationBounds.applies(method, host);
        }
        NodeList<Parameter> parameters = callable.getParameters();
        List<FlowValue> inputs = new ArrayList<>(parameters.size());
        for (int index = 0; index < parameters.size(); index++) {
            Parameter parameter = parameters.get(index);
            parameterNames.add(parameter.getNameAsString());
            if (parameter.isVarArgs()) {
                declaredTypes.put(parameter.getNameAsString(), FlowInitialValues.declaredType(parameter.getType()) + "[]");
            } else {
                rememberType(parameter.getNameAsString(), parameter.getType());
            }
            FlowValue input = overrides.containsKey(index) ? overrides.get(index) : FlowInitialValues.parameterValue(parameter, index, validated);
            inputs.add(input);
            state.assign(parameter.getNameAsString(), input);
            if (symbolic()) {
                state.versions.parameter(
                        parameter.getNameAsString(), parameter.getType().asString());
            }
            if (parameter.isVarArgs() || !parameter.getType().isPrimitiveType()) {
                String runtimeType = context == null ? null : context.runtimeTypes().get(index);
                if (runtimeType == null && (parameter.getType().isArrayType() || parameter.isVarArgs())) {
                    runtimeType = declaredTypes.get(parameter.getNameAsString());
                }
                state.heap.allocate(parameter.getNameAsString(), runtimeType, index, null);
                if (!overrides.containsKey(index) && callable instanceof MethodDeclaration m) {
                    FlowInitialValues.validatedInput(m, parameter, state, host, validated);
                }
            }
        }

        methodBody = body.get();
        randomInputs = null;
        ranges = new FlowRangeRefinement(methodBody, primitiveTypes);
        fields = callable.findAncestor(TypeDeclaration.class)
                .map(host::initialFields)
                .orElse(FlowFields.EMPTY);
        fields.initialize(state, callable instanceof ConstructorDeclaration, declaredTypes, primitiveTypes);
        FlowCaptures.initialize(callable, methodBody, state, declaredTypes, primitiveTypes);
        accesses = new FlowAccesses(methodBody, fields.names());
        correlations = new BranchCorrelations(accesses, primitiveTypes);
        if (context != null) {
            context.apply(state);
        }

        FlowState end = execute(body.get(), state);
        exitState = FlowState.join(exitState, end);

        Set<Integer> nonNullAfterCall = new HashSet<>(NullFailures.from(callable));
        Map<Integer, IntegralRange> bounds = new HashMap<>();
        for (int index = 0; exitState != null && index < parameterNames.size(); index++) {
            FlowValue value = exitState.get(parameterNames.get(index));
            if (value != null && value.isNotNull() && value.param() == index) {
                nonNullAfterCall.add(index);
            }
            // Присваивание параметру меняет только локальную копию. Сужение через проверку
            // и ранний выход, напротив, верно для исходного аргумента.
            if (value != null
                    && value.numeric()
                    && inputs.get(index).numeric()
                    && !value.range().equals(inputs.get(index).range())
                    && !accesses.assignedIn(methodBody).contains(parameterNames.get(index))) {
                bounds.put(index, value.range());
            }
        }
        if (symbolic() && (symbolicReturn == null || symbolicReturn == SymbolicSummary.UNKNOWN)) {
            symbolicReturn = GuardedReturns.compile(callable, body.get().getStatements(), returnType);
        }
        boolean hasStatements = !body.get().getStatements().isEmpty();
        return new FlowSummary(
                returned == null ? FlowValue.unknown() : returned,
                Set.copyOf(dereferencedParams),
                nonNullAfterCall,
                exitState == null && hasStatements,
                mutatesFields,
                Map.of(),
                Set.of(),
                Map.copyOf(bounds),
                new MethodContract(
                        predicateBounds(trueExit, inputs),
                        predicateBounds(falseExit, inputs),
                        exitState == null ? Map.of() : exitState.heap.effects(),
                        symbolicReturn == null ? SymbolicSummary.UNKNOWN : symbolicReturn,
                        receiverWrites(exitState),
                        escaping.empty()
                                ? List.of()
                                : escaping.exits(parameterNames, accesses.assignedIn(methodBody), this::receiverWrites),
                        returnedSequence,
                        exitState == null ? Set.of() : exitState.heap.closedParameters()));
    }

    private Map<String, FlowValue> receiverWrites(FlowState exit) {
        if (!mutatesFields || exit == null) {
            return Map.of();
        }
        Map<String, FlowValue> writes = new HashMap<>();
        for (String field : fields.names()) {
            FlowValue value = exit.get(field);
            if (value != null && (value.isBounded() || value.isNull() || value.isNotNull() && !value.numeric())) {
                writes.put(field.substring(THIS.length()), value.withReason("", null));
            }
        }
        return Map.copyOf(writes);
    }

    private Map<Integer, IntegralRange> predicateBounds(FlowState exit, List<FlowValue> inputs) {
        if (exit == null) {
            return Map.of();
        }
        Map<Integer, IntegralRange> result = new HashMap<>();
        for (int i = 0; i < inputs.size(); i++) {
            String name = parameterNames.get(i);
            FlowValue value = exit.get(name);
            if (inputs.get(i).numeric()
                    && value != null
                    && value.numeric()
                    && !inputs.get(i).range().equals(value.range())
                    && !accesses.assignedIn(methodBody).contains(name)) {
                result.put(i, value.range());
            }
        }
        return Map.copyOf(result);
    }

    // Вызванный метод мог изменить поля: о них известно только то, что было на входе
    private void flushFields(FlowState state) {
        if (state.hasFacts()) {
            state.forgetObservations("this");
        }
        fields.restore(state, currentMethod instanceof ConstructorDeclaration);
    }

    public static String key(Expression expression, FlowState state) {
        return FlowAccessPaths.key(expression, state);
    }

    public static String heapName(Expression expression, FlowState state) {
        return FlowAccessPaths.heapName(expression, state);
    }

    // ---------------------------------------------------------------------------------------------- операторы

    /**
     * @return состояние после оператора либо null, если выполнение за него не проходит
     */
    private FlowState execute(Statement statement, FlowState state) {
        unreachableReported = false;
        terminated = false;
        exitDependsOnArguments = false;
        if (statement instanceof BlockStmt block) {
            return executeAll(block.getStatements(), state);
        }
        if (statement instanceof ExpressionStmt expression) {
            evaluate(expression.getExpression(), state);
            if (terminated) {
                return null;
            }
            // Preconditions.checkState(sourceName != null): дальше выполнение идет, только если условие истинно
            NullAssertions.afterStatement(expression.getExpression(), state);
            Optional<Expression> asserted = assertedCondition(expression.getExpression());
            if (asserted.isPresent()) {
                quietConditions++;
                Branches branches = branch(asserted.get(), state);
                quietConditions--;
                return branches.whenTrue() == null ? state : branches.whenTrue();
            }
            return state;
        }
        if (statement instanceof IfStmt ifStatement) {
            return executeIf(ifStatement, state);
        }
        if (statement instanceof ReturnStmt returnStatement) {
            return executeReturn(returnStatement, state);
        }
        if (statement instanceof ThrowStmt throwStatement) {
            evaluate(throwStatement.getExpression(), state);
            if (lambdaDepth == 0) {
                Expression thrown = unwrap(throwStatement.getExpression());
                (exceptions == null ? escaping : exceptions)
                        .add(
                                thrown instanceof ObjectCreationExpr e
                                        ? e.getType().getNameAsString()
                                        : "",
                                state);
            }
            exitedEarly |= conditionDepth > 0 && lambdaDepth == 0;
            return null;
        }
        if (statement instanceof WhileStmt loop) {
            return executeLoop(loop, loop.getCondition(), loop.getBody(), List.of(), state);
        }
        if (statement instanceof ForStmt loop) {
            loop.getInitialization().forEach(initialization -> evaluate(initialization, state));
            return executeLoop(loop, loop.getCompare().orElse(null), loop.getBody(), loop.getUpdate(), state);
        }
        if (statement instanceof DoStmt loop) {
            return executeDoWhile(loop, state);
        }
        if (statement instanceof ForEachStmt loop) {
            return executeForEach(loop, state);
        }
        if (statement instanceof SwitchStmt switchStatement) {
            return executeSwitch(switchStatement, state);
        }
        if (statement instanceof TryStmt tryStatement) {
            return executeTry(tryStatement, state);
        }
        if (statement instanceof BreakStmt breakStatement) {
            breaks.add(new Break(
                    breakStatement.getLabel().map(label -> label.asString()).orElse(null), state));
            return null;
        }
        if (statement instanceof ContinueStmt continueStatement) {
            continues.add(new Break(
                    continueStatement.getLabel().map(label -> label.asString()).orElse(null), state));
            return null;
        }
        if (statement instanceof YieldStmt yield) {
            FlowValue value = evaluate(yield.getExpression(), state);
            if (switchResult != null && !terminated) {
                switchResult.add(value, state);
            }
            return null;
        }
        if (statement instanceof LabeledStmt labeled) {
            return executeLabeled(labeled, state);
        }
        if (statement instanceof SynchronizedStmt synchronizedStatement) {
            dereference(
                    synchronizedStatement.getExpression(),
                    evaluate(synchronizedStatement.getExpression(), state),
                    synchronizedStatement.getExpression(),
                    state);
            return execute(synchronizedStatement.getBody(), state);
        }
        if (statement instanceof AssertStmt assertion) {
            quietConditions++;
            Branches branches = branch(assertion.getCheck(), state);
            quietConditions--;
            // Утверждения обычно выключены, поэтому путь "условие ложно" тоже продолжается: проверка
            // if (x == null) после assert x != null нужна именно на этот случай. Но null, который пришел
            // только с этого пути, разыменованием не считается - см. isAssertedAway
            return FlowState.join(branches.whenTrue(), branches.whenFalse());
        }
        if (statement instanceof ExplicitConstructorInvocationStmt invocation) {
            invocation.getArguments().forEach(argument -> evaluate(argument, state));
            return state;
        }
        // Объявление локального класса, пустой оператор и все незнакомое состояние не меняет
        return state;
    }

    // checkState(x != null), Assert.isTrue(!items.isEmpty(), "..."): первый аргумент - условие, а не значение
    // (verify(mock) у Mockito под это не подходит)
    private Optional<Expression> assertedCondition(Expression expression) {
        if (!(expression instanceof MethodCallExpr call) || call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        String method = call.getNameAsString();
        if (FlowLibrary.assertsTrue(method)) {
            Expression condition = unwrap(call.getArgument(0));
            boolean isCondition = condition.isBinaryExpr() || condition.isInstanceOfExpr() || isNegation(condition);
            return isCondition ? Optional.of(condition) : Optional.empty();
        }
        // RequestPrecondition.checkArguments(dto != null, "..."), requireResponse(data != null && data.isObject(),
        // "..."),
        // assertTrue("...", user != null): проверка своя, но по имени и по условию в аргументе видно, что это она
        if (!FlowLibrary.looksLikeAssertion(method)
                || ASSERTION_OF_OTHER_KIND.matcher(method).find()) {
            return Optional.empty();
        }
        Expression first = unwrap(call.getArgument(0));
        if (isCheck(first)) {
            return Optional.of(first);
        }
        boolean isMessageFirst = call.getArguments().size() > 1
                && (first.isStringLiteralExpr()
                        || first.isBinaryExpr()
                                && first.findFirst(StringLiteralExpr.class).isPresent());
        return isMessageFirst && isCheck(unwrap(call.getArgument(1)))
                ? Optional.of(unwrap(call.getArgument(1)))
                : Optional.empty();
    }

    private boolean isNegation(Expression expression) {
        return expression instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
    }

    // Условие, а не число и не строка: сравнение, instanceof, отрицание либо их сочетание через && и ||
    private boolean isCheck(Expression expression) {
        if (expression instanceof BinaryExpr binary) {
            return CHECK_OPERATORS.contains(binary.getOperator());
        }
        return expression.isInstanceOfExpr() || isNegation(expression);
    }

    private FlowState executeAll(List<Statement> statements, FlowState state) {
        FlowState current = state;
        for (Statement statement : statements) {
            if (current == null) {
                reportUnreachable(statement);
                return null;
            }
            current = execute(statement, current);
        }
        return current;
    }

    // Компилятор недостижимый код не пропустил бы: раз оператор здесь стоит, выполнение до него не дошло
    // из-за условия, которое всегда истинно, либо метода, который всегда бросает исключение.
    // Одинокий return или throw после такого метода ставят нарочно, чтобы код компилировался
    private void reportUnreachable(Statement statement) {
        boolean isPlaceholder = statement.isReturnStmt() && !exitDependsOnArguments
                || statement.isThrowStmt()
                || statement.isBreakStmt()
                || statement.isContinueStmt();
        if (unreachableReported || isPlaceholder || deathReason.isEmpty()) {
            return;
        }
        unreachableReported = true;
        report(
                FlowAnalysis.Kind.UNREACHABLE_CODE,
                statement,
                "Код недостижим: " + deathReason + ", и выполнение сюда не доходит;"
                        + " либо в условии ошибка, либо этот код лишний");
    }

    private FlowState executeIf(IfStmt statement, FlowState state) {
        Expression condition = statement.getCondition();
        Branches branches = branch(condition, state);
        SmtFormula.Comparison selector = symbolic() && branches.whenTrue() != null && branches.whenFalse() != null
                ? predicate(unwrap(condition), state)
                : null;
        conditionDepth++;
        FlowState thenEnd = branches.whenTrue() == null ? null : execute(statement.getThenStmt(), branches.whenTrue());
        FlowState elseEnd = branches.whenFalse();
        if (elseEnd != null && statement.getElseStmt().isPresent()) {
            elseEnd = execute(statement.getElseStmt().get(), elseEnd);
        }
        conditionDepth--;

        FlowState joined = FlowState.join(thenEnd, elseEnd);
        if (thenEnd != null && elseEnd != null && joined != thenEnd) {
            joined.versions.mergeBranches(selector, thenEnd.versions, elseEnd.versions);
            correlations.correlate(statement, thenEnd, elseEnd, joined);
            FilteredAlternatives.refine(statement, joined);
        }
        return joined;
    }

    private FlowState executeReturn(ReturnStmt statement, FlowState state) {
        lastCondition = null;
        FlowValue value = statement
                .getExpression()
                .map(expression -> evaluate(expression, state))
                .orElse(null);
        if (lambdaDepth > 0
                || terminated && exceptions != null
                || terminated
                        && statement
                                .getExpression()
                                .map(this::unwrap)
                                .filter(Expression::isMethodCallExpr)
                                .isPresent()) {
            return null;
        }
        if (symbolic() && value != null) {
            Expression expr = unwrap(statement.getExpression().orElseThrow());
            SmtFormula.Term term = BOOLEAN_TYPE.equals(returnType)
                    ? null
                    : SymbolicSummary.cast(returnType, state.versions.resolve(formulas.read(expr, primitiveTypes)));
            SmtFormula.Comparison predicate = BOOLEAN_TYPE.equals(returnType) ? predicate(expr, state) : null;
            SymbolicSummary result = SymbolicSummary.of(currentMethod, term, predicate);
            if (result == SymbolicSummary.UNKNOWN
                    && methodBody.getStatements().size() == 1
                    && methodBody.getStatement(0) == statement) {
                result = SymbolicSummary.read(expr, parameterNames, returnType, state);
            }
            if (symbolicReturn == null) {
                symbolicReturn = result;
            } else if (!symbolicReturn.equals(result)) {
                symbolicReturn = SymbolicSummary.UNKNOWN;
            }
        } else if (symbolic()) {
            symbolicReturn = SymbolicSummary.UNKNOWN;
        }
        if (value != null && (value.numeric() || value.fp() != null)) {
            value = convert(value, returnType);
        }
        if (BOOLEAN_TYPE.equals(returnType) && value != null && silent == 0) {
            Expression expr = statement.getExpression().map(this::unwrap).orElse(null);
            boolean direct = expr instanceof BinaryExpr binary && isLogical(binary)
                    || expr instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
            Branches paths = direct && lastCondition != null
                    ? lastCondition
                    : new Branches(value.isConstant(0) ? null : state, value.isConstant(1) ? null : state);
            trueExit = FlowState.join(trueExit, paths.whenTrue());
            falseExit = FlowState.join(falseExit, paths.whenFalse());
        }
        exitedEarly |= conditionDepth > 0;
        // if (name == null) return null; - метод лишь отражает состояние поля. Что в поле, вызывающий код
        // знает лучше: для него такой метод равносилен геттеру, и о результате ничего утверждать нельзя
        if (value != null
                && value.isNullish()
                && !(context != null && value.isNull())
                && (isFieldCheckedForNull(state) || isNullOnlyForEmptyArgument(statement))) {
            value = FlowValue.unknown();
        }
        if (value != null
                && silent == 0
                && methodBody.getStatements().size() == 1
                && methodBody.getStatement(0) == statement) {
            Sequence sequence = sequenceOf(statement.getExpression().orElseThrow(), state);
            if (sequence != null
                    && Set.of(
                                    Sequence.Kind.FUTURE,
                                    Sequence.Kind.MONO,
                                    Sequence.Kind.FLUX,
                                    Sequence.Kind.LIST,
                                    Sequence.Kind.SET,
                                    Sequence.Kind.MAP)
                            .contains(sequence.kind())) {
                returnedSequence = sequence;
            }
        }
        if (value != null) {
            // Причину показываем в месте вызова, поэтому привязываем ее к самому return
            FlowValue described =
                    value.isNullish() && value.origin() == null ? value.withReason(value.reason(), statement) : value;
            returned = returned == null ? described : joinReturned(returned, described);
        }
        exitState = FlowState.join(exitState, state);
        return null;
    }

    // if (value == null || value.isEmpty()) return null; return string != null ? read(string) : null:
    // null выходит, только когда пуст сам аргумент - метод передает его пустоту дальше, как toJsonNode(json).
    // Что в аргументе, вызывающий код знает лучше, и о результате вообще ничего утверждать нельзя
    private boolean isNullOnlyForEmptyArgument(ReturnStmt statement) {
        Set<String> parameters = statement.findAncestor(CallableDeclaration.class).stream()
                .flatMap(callable -> ((CallableDeclaration<?>) callable).getParameters().stream())
                .map(parameter -> parameter.getNameAsString())
                .collect(Collectors.toSet());
        Optional<Expression> returned = statement.getExpression().map(this::unwrap);
        if (parameters.isEmpty() || returned.isEmpty()) {
            return false;
        }
        if (returned.get() instanceof ConditionalExpr conditional) {
            boolean nullWhenTrue = unwrap(conditional.getThenExpr()).isNullLiteralExpr();
            return nullWhenTrue
                    ? isEmptinessCheck(conditional.getCondition(), parameters)
                    : parameters.stream().anyMatch(name -> isPresenceCheck(conditional.getCondition(), name));
        }
        Node child = statement;
        Node parent = statement.getParentNode().orElse(null);
        while (parent instanceof BlockStmt block && block.getStatements().size() == 1) {
            child = parent;
            parent = parent.getParentNode().orElse(null);
        }
        Node thenBranch = child;
        // switch (type) { case SECOND: return seconds; ... default: return null; } - защитная ветка на значение,
        // которого не бывает: о результате для настоящих значений она ничего не говорит
        if (parent instanceof SwitchEntry entry
                && entry.getLabels().isEmpty()
                && entry.getParentNode().orElse(null) instanceof SwitchStmt choice
                && unwrap(choice.getSelector()) instanceof NameExpr selector
                && parameters.contains(selector.getNameAsString())) {
            return true;
        }
        return parent instanceof IfStmt branch
                && branch.getThenStmt() == thenBranch
                && isEmptinessCheck(branch.getCondition(), parameters);
    }

    // value == null || value.isEmpty(), isBlank(address) || group == null: каждая часть - о пустоте какого-то параметра
    private boolean isEmptinessCheck(Expression condition, Set<String> parameters) {
        Expression value = unwrap(condition);
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.OR) {
            return isEmptinessCheck(binary.getLeft(), parameters) && isEmptinessCheck(binary.getRight(), parameters);
        }
        return parameters.stream().anyMatch(name -> isEmptinessCheck(value, name));
    }

    // value == null, value == null || value.isEmpty(), StringUtils.isEmpty(value): каждая часть - о самом параметре
    private boolean isEmptinessCheck(Expression condition, String name) {
        Expression value = unwrap(condition);
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.OR) {
            return isEmptinessCheck(binary.getLeft(), name) && isEmptinessCheck(binary.getRight(), name);
        }
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.EQUALS) {
            return Guards.isNullCheck(binary, name);
        }
        if (value instanceof MethodCallExpr call && EMPTINESS_CHECKS.contains(call.getNameAsString())) {
            return call.getScope()
                            .filter(scope -> scope.toString().equals(name))
                            .isPresent()
                    || call.getArguments().size() == 1
                            && call.getArgument(0).toString().equals(name);
        }
        return false;
    }

    // value != null ? read(value) : null
    private boolean isPresenceCheck(Expression condition, String name) {
        Expression value = unwrap(condition);
        return value instanceof BinaryExpr binary
                && binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                && Guards.isNullCheck(binary, name);
    }

    private boolean isFieldCheckedForNull(FlowState state) {
        return fields.names().stream()
                .map(state::get)
                .anyMatch(value -> value != null && value.isNull() && CHECKED_FOR_NULL.equals(value.reason()));
    }

    // Метод, который где-то возвращает null, а где-то - неизвестно что, может вернуть null
    private FlowValue joinReturned(FlowValue first, FlowValue second) {
        return first.join(second);
    }

    private FlowState executeLoop(
            Statement loop, Expression condition, Statement body, List<Expression> update, FlowState state) {
        String label = labelOf(loop);
        LoopInvariant invariant = LoopInvariant.infer(condition, body, update, state, primitiveTypes);
        LoopInvariant.Accumulator accelerated =
                invariant == null ? null : invariant.accelerate(body, update, state, primitiveTypes);
        FlowState entry = stabilize(loop, state, head -> {
            Branches branches = condition == null ? new Branches(head, null) : branch(condition, head);
            return branches.whenTrue() == null ? null : iterate(body, update, branches.whenTrue(), label);
        });

        int breaksBefore = breaks.size();
        if (invariant != null) {
            invariant.apply(entry, false, symbolic());
            if (symbolic()) {
                invariant.companion(state, entry, body, update, primitiveTypes);
            }
        }
        Branches branches = condition == null ? new Branches(entry, null) : branch(condition, entry);
        if (invariant != null) {
            invariant.apply(branches.whenFalse(), true, symbolic());
        }
        if (accelerated != null && branches.whenFalse() != null) {
            accelerated.apply(branches.whenFalse());
        }
        if (branches.whenTrue() != null) {
            if (invariant != null) {
                invariant.enterBody(branches.whenTrue());
            }
            iterate(body, update, branches.whenTrue().copy(), label);
        }
        return FlowState.join(branches.whenFalse(), takeBreaks(breaksBefore, null));
    }

    private FlowState executeDoWhile(DoStmt loop, FlowState state) {
        String label = labelOf(loop);
        FlowState entry = stabilize(loop, state, head -> {
            FlowState end = iterate(loop.getBody(), List.of(), head, label);
            return end == null ? null : branch(loop.getCondition(), end).whenTrue();
        });

        int breaksBefore = breaks.size();
        FlowState end = iterate(loop.getBody(), List.of(), entry, label);
        FlowState exit = end == null ? null : branch(loop.getCondition(), end).whenFalse();
        return FlowState.join(exit, takeBreaks(breaksBefore, null));
    }

    private FlowState executeForEach(ForEachStmt loop, FlowState state) {
        Expression iterable = loop.getIterable();
        boolean atLeastOnce = CollectionContracts.nonEmpty(iterable, state);
        dereference(iterable, evaluate(iterable, state), iterable, state);
        String label = labelOf(loop);
        FlowState entry = stabilize(
                loop, state, head -> iterate(loop.getBody(), List.of(), declareLoopVariable(loop, head), label));

        int breaksBefore = breaks.size();
        FlowState after = iterate(loop.getBody(), List.of(), declareLoopVariable(loop, entry.copy()), label);
        // Если коллекция точно непустая, путь с нулём итераций исключён. Учитываем и выход по break.
        return FlowState.join(atLeastOnce ? after : entry, takeBreaks(breaksBefore, null));
    }

    private FlowState declareLoopVariable(ForEachStmt loop, FlowState state) {
        loop.getVariable().getVariables().forEach(variable -> {
            rememberType(variable.getNameAsString(), variable.getType());
            String variableName = variable.getNameAsString();
            state.assign(variableName, typedUnknown(variable.getType()));
            bindElements(variableName, sequenceOf(loop.getIterable(), state), state);
        });
        // Тело выполняется, только если в коллекции есть элементы: внутри цикла mappings.isEmpty() ложно.
        // result = mappings.isEmpty() ? null : new ArrayList<>() здесь уже не null
        if (unwrap(loop.getIterable()) instanceof NameExpr iterable) {
            String name = iterable.getNameAsString();
            learnSize(
                    name,
                    FlowValue.number(1, FlowValue.MAX).withReason("цикл перебирает элементы коллекции", loop),
                    Set.of(name),
                    state);
        }
        return state;
    }

    /**
     * Ищет состояние в начале итерации, верное для любой итерации: проходит по телу цикла, сливает состояние
     * в конце тела с состоянием в начале и повторяет, пока оно меняется. Находки в этих проходах не записываются.
     *
     * @param iteration один проход: по состоянию в начале итерации возвращает состояние перед следующей
     *                  либо null, если следующей итерации не будет
     */
    private FlowState stabilize(Statement loop, FlowState before, UnaryOperator<FlowState> iteration) {
        FlowState entry = before.copy();
        NavigableSet<Long> thresholds = LoopInvariant.thresholds(loop);
        int breaksBefore = breaks.size();
        int continuesBefore = continues.size();
        silent++;
        try {
            for (int pass = 0; pass < MAX_LOOP_PASSES; pass++) {
                FlowState back = iteration.apply(entry.copy());
                truncate(breaks, breaksBefore);
                truncate(continues, continuesBefore);
                if (back == null) {
                    return entry;
                }
                FlowState next = entry.widenedBy(
                        back, primitiveTypes, pass < 3 ? thresholds : java.util.Collections.emptyNavigableSet());
                if (next.sameAs(entry)) {
                    next.narrowLoop(before, back);
                    return next;
                }
                entry = next;
            }
        } finally {
            silent--;
        }
        // Состояние так и не устоялось: о переменных, которые меняются в цикле, не утверждаем ничего
        entry.forget(accesses.assignedIn(loop), false, primitiveTypes);
        return entry;
    }

    /**
     * @return состояние после тела цикла и выражений обновления: с ним начнется следующая итерация
     */
    private FlowState iterate(Statement body, List<Expression> update, FlowState start, String label) {
        int continuesBefore = continues.size();
        conditionDepth++;
        FlowState end = execute(body, start);
        FlowState beforeUpdate = FlowState.join(end, takeContinues(continuesBefore, label));
        if (beforeUpdate != null) {
            update.forEach(expression -> evaluate(expression, beforeUpdate));
        }
        conditionDepth--;
        return beforeUpdate;
    }

    // continue без метки либо с меткой этого цикла
    private FlowState takeContinues(int from, String label) {
        FlowState joined = null;
        for (int index = continues.size() - 1; index >= from; index--) {
            Break jump = continues.get(index);
            if (jump.label() == null || jump.label().equals(label)) {
                joined = FlowState.join(joined, jump.state());
                continues.remove(index);
            }
        }
        return joined;
    }

    private void truncate(List<Break> jumps, int size) {
        while (jumps.size() > size) {
            jumps.remove(jumps.size() - 1);
        }
    }

    private String labelOf(Statement loop) {
        return loop.getParentNode()
                .filter(parent -> parent instanceof LabeledStmt)
                .map(parent -> ((LabeledStmt) parent).getLabel().asString())
                .orElse(null);
    }

    private FlowState executeLabeled(LabeledStmt labeled, FlowState state) {
        int breaksBefore = breaks.size();
        FlowState end = execute(labeled.getStatement(), state);
        return FlowState.join(end, takeBreaks(breaksBefore, labeled.getLabel().asString()));
    }

    /**
     * @param label null - break без метки; иначе только break с этой меткой
     * @return слияние состояний всех подходящих break, сделанных после отметки
     */
    private FlowState takeBreaks(int from, String label) {
        FlowState joined = null;
        for (int index = breaks.size() - 1; index >= from; index--) {
            Break exit = breaks.get(index);
            boolean matches = label == null ? exit.label() == null : label.equals(exit.label());
            if (matches) {
                joined = FlowState.join(joined, exit.state());
                breaks.remove(index);
            }
        }
        return joined;
    }

    private FlowState executeSwitch(SwitchStmt statement, FlowState state) {
        return switchBranches(statement.getSelector(), statement.getEntries(), statement, state, null);
    }

    private FlowState switchBranches(
            Expression selector, List<SwitchEntry> entries, Node statement, FlowState state, SwitchResult result) {
        FlowValue selected = evaluate(selector, state);
        boolean handlesNull =
                entries.stream().flatMap(entry -> entry.getLabels().stream()).anyMatch(Expression::isNullLiteralExpr);
        if (!handlesNull) {
            dereference(selector, selected, selector, state);
        }
        SwitchPaths paths = new SwitchPaths(selector, selected, entries, state);
        int breaksBefore = breaks.size();
        FlowState exits = null;
        FlowState fallThrough = null;
        boolean hasDefault = false;
        conditionDepth++;
        for (SwitchEntry entry : entries) {
            hasDefault |= entry.getLabels().isEmpty();
            FlowState entryState = FlowState.join(paths.start(entry), fallThrough);
            if (entryState == null) {
                continue;
            }
            if (result != null
                    && entry.getType() == SwitchEntry.Type.EXPRESSION
                    && entry.getStatements().size() == 1
                    && entry.getStatements().get(0) instanceof ExpressionStmt expression) {
                terminated = false;
                FlowValue value = evaluate(expression.getExpression(), entryState);
                if (!terminated) {
                    result.add(value, entryState);
                }
                fallThrough = null;
                continue;
            }
            FlowState end = executeAll(entry.getStatements(), entryState);
            if (entry.getType() == SwitchEntry.Type.STATEMENT_GROUP) {
                fallThrough = end;
            } else {
                // Ветка со стрелкой в следующую не проваливается
                exits = FlowState.join(exits, end);
                fallThrough = null;
            }
        }
        conditionDepth--;
        exits = FlowState.join(exits, fallThrough);
        exits = FlowState.join(exits, takeBreaks(breaksBefore, null));
        if (!hasDefault && result == null) {
            FlowState unmatched;
            if (paths.numeric) {
                unmatched = paths.startRange(paths.remaining);
            } else {
                // У исчерпывающего switch по enum такой ветки может не быть.
                unmatched = state.copy();
                unmatched.forget(accesses.assignedIn(statement), false, primitiveTypes);
            }
            exits = FlowState.join(exits, unmatched);
        }
        return exits;
    }

    // Метки вычисляем до обхода веток, так как default может стоять первым.
    private final class SwitchPaths {
        private final FlowState initial;
        private final Expression selector;
        private final FlowValue selected;
        private final Map<SwitchEntry, IntegralRange> cases = new java.util.IdentityHashMap<>();
        private IntegralRange remaining;
        private boolean numeric;

        public SwitchPaths(Expression selector, FlowValue selected, List<SwitchEntry> entries, FlowState state) {
            this.initial = state;
            this.selector = subject(unwrap(selector));
            this.selected = selected;
            if (!selected.numeric()) {
                return;
            }
            remaining = selected.range();
            for (SwitchEntry entry : entries) {
                IntegralRange accepted = null;
                for (Expression label : entry.getLabels()) {
                    FlowValue constant = caseValue(unwrap(label), state);
                    if (constant == null || !constant.isConstant()) {
                        return;
                    }
                    IntegralRange match = selected.range().intersect(constant.range());
                    if (match != null) {
                        accepted = accepted == null ? match : accepted.union(match);
                    }
                    if (remaining != null) {
                        remaining = remaining.excluding(constant.min());
                    }
                }
                cases.put(entry, accepted);
            }
            numeric = true;
        }

        public FlowState start(SwitchEntry entry) {
            if (!numeric) {
                return initial.copy();
            }
            return startRange(entry.getLabels().isEmpty() ? remaining : cases.get(entry));
        }

        public FlowState startRange(IntegralRange range) {
            if (range == null) {
                return null;
            }
            FlowState branch = initial.copy();
            narrow(branch, selector, selected.withRange(range));
            return branch.propagateBounds() ? branch : null;
        }
    }

    private FlowValue caseValue(Expression expression, FlowState state) {
        if (expression instanceof LiteralExpr literal) {
            return literalValue(literal);
        }
        if (expression instanceof FieldAccessExpr access) {
            return numericLimit(access, state);
        }
        if (expression instanceof UnaryExpr unary
                && unary.getOperator() == UnaryExpr.Operator.MINUS
                && unary.getExpression() instanceof LiteralExpr literal) {
            FlowValue value = literalValue(literal);
            if (value.isConstant()) {
                return FlowValue.number(
                        IntegralRange.constant(-value.min(), value.range().wide()));
            }
        }
        return null;
    }

    private record Exits(FlowValue value, FlowState state, FlowState yes, FlowState no) {}

    private Exits takeExits() {
        Exits saved = new Exits(returned, exitState, trueExit, falseExit);
        returned = null;
        exitState = trueExit = falseExit = null;
        return saved;
    }

    private void mergeExits(Exits exits) {
        if (exits.value != null) {
            returned = returned == null ? exits.value : joinReturned(returned, exits.value);
        }
        exitState = FlowState.join(exitState, exits.state);
        trueExit = FlowState.join(trueExit, exits.yes);
        falseExit = FlowState.join(falseExit, exits.no);
    }

    private FlowState executeTry(TryStmt statement, FlowState state) {
        FlowState before = state.copy();
        int oldBreaks = breaks.size();
        int oldContinues = continues.size();
        Exits earlier = takeExits();
        ExceptionPaths outer = exceptions;
        ExceptionPaths thrown = exceptions = new ExceptionPaths();
        statement.getResources().forEach(resource -> evaluate(resource, state));
        BlockStmt body = statement.getTryBlock();
        FlowState normal = execute(body, state);
        if (!statement.getResources().isEmpty()) {
            resources.closeResources(statement, normal);
            resources.closeResources(statement, exitState);
            for (int i = oldBreaks; i < breaks.size(); i++) {
                resources.closeResources(statement, breaks.get(i).state);
            }
            for (int i = oldContinues; i < continues.size(); i++) {
                resources.closeResources(statement, continues.get(i).state);
            }
        }

        conditionDepth++;
        // Исключения из catch уже не попадают в другие обработчики этого же try.
        ExceptionPaths fromCatch = exceptions = new ExceptionPaths();
        boolean uncertain = thrown.hasUnknown();
        for (CatchClause clause : statement.getCatchClauses()) {
            FlowState caught = thrown.take(clause);
            if (caught == null) {
                if (thrown.hasKnownSource()) {
                    continue;
                }
                caught = before.copy();
                caught.forget(accesses.assignedIn(body), true, primitiveTypes);
            }
            if (uncertain) {
                forgetTouched(body, caught);
            }
            correlations.correlateGuardedStart(statement, caught);
            caught.assign(
                    clause.getParameter().getNameAsString(),
                    FlowValue.notNull("пойманное исключение", clause.getParameter()));
            normal = FlowState.join(normal, execute(clause.getBody(), caught));
        }
        exceptions = outer;
        fromCatch.forward(thrown, null);
        if (statement.getFinallyBlock().isPresent()) {
            Exits pending = takeExits();
            FlowState input = FlowState.join(normal, FlowState.join(pending.state, thrown.merged()));
            for (int i = oldBreaks; i < breaks.size(); i++) {
                input = FlowState.join(input, breaks.get(i).state);
            }
            for (int i = oldContinues; i < continues.size(); i++) {
                input = FlowState.join(input, continues.get(i).state);
            }
            if (input == null) {
                input = before;
                input.forget(accesses.assignedIn(statement), true, primitiveTypes);
                forgetTouched(statement, input);
            }
            correlations.correlateGuardedStart(statement, input);
            int pendingBreaks = breaks.size();
            int pendingContinues = continues.size();
            FlowState after = execute(statement.getFinallyBlock().get(), input.copy());
            if (after == null) {
                // Безусловный return/throw в finally отменяет прежний способ выхода.
                breaks.subList(oldBreaks, pendingBreaks).clear();
                continues.subList(oldContinues, pendingContinues).clear();
                normal = null;
            } else {
                if (normal != null) {
                    // Присваивания на пути исключения не должны попадать в обычное продолжение.
                    normal = normal == input || silent > 0
                            ? after
                            : normalFinally(statement.getFinallyBlock().get(), normal);
                }
                if (pending.state != null) {
                    mergeExits(new Exits(pending.value, after.copy(), pending.yes, pending.no));
                }
                thrown.forward(
                        outer == null ? escaping : outer,
                        path -> silent > 0
                                ? after
                                : normalFinally(statement.getFinallyBlock().orElseThrow(), path));
                for (int i = oldBreaks; i < pendingBreaks; i++) {
                    breaks.set(i, new Break(breaks.get(i).label, after.copy()));
                }
                for (int i = oldContinues; i < pendingContinues; i++) {
                    continues.set(i, new Break(continues.get(i).label, after.copy()));
                }
            }
        } else {
            thrown.forward(outer == null ? escaping : outer, null);
        }
        mergeExits(earlier);
        conditionDepth--;
        return normal;
    }

    private FlowState normalFinally(BlockStmt block, FlowState normal) {
        Exits saved = takeExits();
        ExceptionPaths outer = exceptions;
        int oldBreaks = breaks.size();
        int oldContinues = continues.size();
        boolean wasTerminated = terminated;
        exceptions = new ExceptionPaths();
        silent++;
        try {
            return execute(block, normal.copy());
        } finally {
            silent--;
            exceptions = outer;
            terminated = wasTerminated;
            truncate(breaks, oldBreaks);
            truncate(continues, oldContinues);
            takeExits();
            mergeExits(saved);
        }
    }

    // -------------------------------------------------------------------------------------------- выражения

    /**
     * Вычисляет выражение: возвращает то, что известно о результате, и меняет состояние (присваивания, ++).
     * По пути проверяет обращения к значениям, которые могут быть null
     */
    private FlowValue evaluate(Expression expression, FlowState state) {
        FlowValue value = evaluateValue(expression, state);
        checkUnboxing(expression, value);
        return value;
    }

    private void checkUnboxing(Expression expression, FlowValue value) {
        if (value != null && value.isNull() && canReport() && FlowUnboxing.required(expression)
                && !CodeContexts.handlesRuntimeFailure(expression, "NullPointerException")) {
            report(FlowAnalysis.Kind.NULL_DEREFERENCE, expression,
                    "Распаковка '" + snippet(expression) + "' в примитив вызывает NullPointerException. "
                            + "На этом пути значение равно null: " + describe(expression, value),
                    Confidence.CONFIRMED, value.origin());
        }
    }

    private FlowValue evaluateValue(Expression expression, FlowState state) {
        if (exceptions != null
                && lambdaDepth == 0
                && (expression instanceof ArrayAccessExpr
                        || expression instanceof CastExpr
                        || expression instanceof ObjectCreationExpr
                                && !(expression.getParentNode().orElse(null) instanceof ThrowStmt))) {
            exceptions.add("", state);
        }
        if (expression instanceof EnclosedExpr enclosed) {
            return evaluate(enclosed.getInner(), state);
        }
        if (expression instanceof NullLiteralExpr) {
            return FlowValue.nullValue("задано как null", expression);
        }
        if (expression instanceof LiteralExpr literal) {
            return literalValue(literal);
        }
        if (expression instanceof NameExpr name) {
            String variable = key(expression, state);
            if (variable == null && state.hasFacts()) {
                FlowValue prior = state.fact(name.getNameAsString());
                if (prior != null && VolatileRead.repeated(prior)) {
                    return prior;
                }
            }
            return variable == null ? FlowValue.unknown() : state.get(variable);
        }
        if (expression instanceof VariableDeclarationExpr declaration) {
            declaration.getVariables().forEach(variable -> declare(variable, state));
            return FlowValue.unknown();
        }
        if (expression instanceof AssignExpr assignment) {
            return evaluateAssignment(assignment, state);
        }
        if (expression instanceof UnaryExpr unary) {
            return evaluateUnary(unary, state);
        }
        if (expression instanceof BinaryExpr binary) {
            return isLogical(binary) ? evaluateCondition(binary, state) : evaluateArithmetic(binary, state);
        }
        if (expression instanceof InstanceOfExpr) {
            return evaluateCondition(expression, state);
        }
        if (expression instanceof ConditionalExpr conditional) {
            return evaluateConditional(conditional, state, null);
        }
        if (expression instanceof MethodCallExpr call) {
            return evaluateCall(call, state);
        }
        if (expression instanceof FieldAccessExpr access) {
            return evaluateFieldAccess(access, state);
        }
        if (expression instanceof ArrayAccessExpr access) {
            return evaluateArrayAccess(access, state);
        }
        if (expression instanceof CastExpr cast) {
            FlowValue value = evaluate(cast.getExpression(), state);
            return convert(value, cast.getType().asString());
        }
        if (expression instanceof ObjectCreationExpr creation) {
            creation.getScope().ifPresent(scope -> evaluate(scope, state));
            List<FlowValue> inputs = new ArrayList<>();
            creation.getArguments().forEach(argument -> inputs.add(evaluate(argument, state)));
            Map<String, Integer> bindings = host.constructorFields(creation);
            FlowValue httpBody = HttpBodyFactories.construct(creation, inputs);
            if (httpBody != null) {
                constructed.put(creation, Map.of(HttpBodyFactories.PROPERTY, httpBody));
            } else if (MapEntryContents.supported(creation)) {
                constructed.put(creation, MapEntryContents.fields(inputs));
            } else if (!bindings.isEmpty()) {
                Map<String, FlowValue> values = new HashMap<>();
                bindings.forEach((field, index) -> values.put(field, inputs.get(index)));
                constructed.put(creation, values);
            }
            Sequence queue = QueueShape.construct(creation, inputs, value -> sequenceOf(value, state));
            if (queue != null) {
                if (canReport() && queue.queue().rejectsNull() && !inputs.isEmpty()) {
                    Sequence contents = sequenceOf(creation.getArgument(inputs.size() - 1), state);
                    if (contents != null && contents.collection() && contents.values().stream().anyMatch(FlowValue::isNull)
                            && !CodeContexts.handlesRuntimeFailure(creation, "NullPointerException")) {
                        report(FlowAnalysis.Kind.QUEUE_NULL, creation, "Конструктор " + queue.queue().type()
                                + " получает коллекцию с элементом null. Возникает NullPointerException",
                                Confidence.CONFIRMED);
                    }
                }
                sequences.put(creation, queue);
                return FlowValue.notNull("создана очередь или стек", expression);
            }
            if (creation.getArguments().size() == 1 && creation.getAnonymousClassBody().isEmpty()) {
                Sequence original = sequenceOf(creation.getArgument(0), state);
                if (original != null) {
                    Sequence snapshot = Containers.construct(creation.getType().getNameAsString(), original);
                    if (snapshot != null) {
                        sequences.put(creation, snapshot);
                        return FlowValue.notNull("копия коллекции", expression);
                    }
                }
            }
            creation.getArguments().stream()
                    .map(this::unwrap)
                    .filter(argument -> argument.isNameExpr() || argument.isFieldAccessExpr())
                    .forEach(argument -> state.forgetFactsOf(argument.toString()));
            // Конструктор может изменить переданный объект или сохранить ссылку для обратного вызова.
            if (creation.getArguments().stream().map(this::unwrap).anyMatch(Expression::isThisExpr)) {
                flushFields(state);
                mutatesFields = true;
            }
            if (Set.of("ArrayList", "LinkedList", "Vector")
                            .contains(creation.getType().getNameAsString())
                    && creation.getArguments().isEmpty()
                    && creation.getAnonymousClassBody().isEmpty()) {
                sequences.put(creation, new Sequence(Sequence.Kind.LIST, List.of()));
            }
            if (creation.getArguments().isEmpty()
                    && creation.getAnonymousClassBody().isEmpty()) {
                String type = creation.getType().getNameAsString();
                if (Set.of("HashMap", "LinkedHashMap").contains(type)
                        && LibraryTypes.compatible(creation.getType(), "java.util." + type)) {
                    sequences.put(creation, new Sequence(Sequence.Kind.MAP, List.of()));
                }
                if (Set.of("HashSet", "LinkedHashSet", "TreeSet").contains(type)
                        && LibraryTypes.compatible(creation.getType(), "java.util." + type)) {
                    sequences.put(creation, new Sequence(Sequence.Kind.SET, List.of()));
                }
            }
            return FlowValue.notNull("объект создан через new", expression);
        }
        if (expression instanceof ArrayCreationExpr creation) {
            return evaluateArrayCreation(creation, state);
        }
        if (expression instanceof ArrayInitializerExpr initializer) {
            List<Element> values = new ArrayList<>();
            boolean simple =
                    initializer.getValues().stream().allMatch(item -> item.isNameExpr() || item.isLiteralExpr());
            for (Expression item : initializer.getValues()) {
                FlowValue value = evaluate(item, state);
                if (values.size() < HeapState.MAX_PROPERTIES) {
                    String alias = simple && !value.numeric() && value.fp() == null && !value.isNull()
                            ? key(item, state)
                            : null;
                    values.add(new Element(value, storedTerm(item, value, state), alias));
                }
            }
            arrays.remember(initializer, values);
            return FlowValue.array(initializer.getValues().size(), expression);
        }
        if (expression instanceof LambdaExpr lambda) {
            evaluateLambda(lambda, state, null);
            return FlowValue.notNull("лямбда", expression);
        }
        if (expression instanceof MethodReferenceExpr reference) {
            // user::getName вычисляет user сразу, в месте создания ссылки
            Expression scope = reference.getScope();
            // items.forEach(result::add): через ссылку на метод объект изменят позже
            state.forgetFactsOf(scope.toString());
            if (key(scope, state) != null) {
                dereference(scope, evaluate(scope, state), reference, state);
            }
            return FlowValue.notNull("ссылка на метод", expression);
        }
        if (expression instanceof SwitchExpr switchExpression) {
            return evaluateSwitch(switchExpression, state);
        }
        if (expression.isThisExpr() || expression.isClassExpr() || expression.isSuperExpr()) {
            return FlowValue.notNull("ссылка на объект", expression);
        }
        return FlowValue.unknown();
    }

    private void declare(VariableDeclarator variable, FlowState state) {
        String name = variable.getNameAsString();
        rememberType(name, variable.getType());
        Expression initializer = variable.getInitializer().orElse(null);
        if (initializer == null) {
            state.assign(name, typedUnknown(variable.getType()));
            return;
        }
        if (unwrap(initializer) instanceof ConditionalExpr conditional) {
            evaluateConditional(conditional, state, name);
        } else {
            state.assign(name, assigned(name, evaluate(initializer, state), variable));
        }
        if (variable.getType().isVarType()) {
            inferType(name, initializer, state);
        }
        if (state.get(name).numeric() && initializer.isBinaryExpr()) {
            Congruence.read(formulas.read(initializer, primitiveTypes), state).store(name, state);
        }
        if (symbolic() && primitiveTypes.containsKey(name)) {
            if (BOOLEAN_TYPE.equals(primitiveTypes.get(name))) {
                state.versions.defineTest(name, predicate(unwrap(initializer), state));
            } else {
                state.versions.define(
                        name,
                        SymbolicSummary.cast(
                                primitiveTypes.get(name),
                                state.versions.resolve(formulas.read(initializer, primitiveTypes))));
            }
        }
        if (!(unwrap(initializer) instanceof ConditionalExpr)) {
            bind(name, initializer, state);
        }
        rememberCopy(name, initializer, state);
        correlateFlag(name, initializer, state);
        correlateConditional(name, initializer, state);
        learnCreated(name, initializer, state);
    }

    // identity = fetches.isEmpty() ? null : new HashMap<>(): проверка fetches.isEmpty() ниже скажет, null ли identity
    private void correlateConditional(String name, Expression initializer, FlowState state) {
        Expression value = unwrap(initializer);
        if (!(value instanceof ConditionalExpr conditional)) {
            return;
        }
        boolean thenNull = unwrap(conditional.getThenExpr()).isNullLiteralExpr();
        boolean elseNull = unwrap(conditional.getElseExpr()).isNullLiteralExpr();
        FlowValue current = state.get(name);
        if (thenNull == elseNull || current == null) {
            return;
        }
        // Node params = isFnLiteral ? fn.getFirstChild() : null; ниже isFnLiteral ? params.getNext() : null
        Expression flag = unwrap(conditional.getCondition());
        if (flag instanceof NameExpr && !flag.toString().equals(name)) {
            state.correlate(new FlowState.Correlation(
                    name,
                    flag.toString(),
                    !thenNull,
                    current.withNullness(
                            FlowValue.Nullness.NOT_NULL, "значение выбрано по условию '" + flag + "'", conditional),
                    Set.of(flag.toString())));
            return;
        }
        if (!(flag instanceof MethodCallExpr condition)) {
            return;
        }
        String text = condition.toString();
        state.implyByCondition(
                text,
                thenNull,
                name,
                current.withNullness(
                        FlowValue.Nullness.NULL, "задано как null при условии '" + text + "'", conditional));
        state.implyByCondition(
                text,
                !thenNull,
                name,
                current.withNullness(
                        FlowValue.Nullness.NOT_NULL, "значение выбрано по условию '" + text + "'", conditional));
    }

    // new ArrayList<>() пуст, Optional.empty() пуст, Optional.of(x) не пуст
    private void learnCreated(String name, Expression initializer, FlowState state) {
        Expression value = unwrap(initializer);
        Set<String> names = Set.of(name);
        if (value instanceof ObjectCreationExpr creation
                && creation.getArguments().isEmpty()
                && creation.getAnonymousClassBody().isEmpty()
                && FlowLibrary.isCollection(creation.getType().getNameAsString())) {
            learnSize(name, FlowValue.number(0, 0).withReason("коллекция создана пустой", creation), names, state);
            return;
        }
        Boolean present = optionalFactory(value, state);
        if (present != null) {
            learnPresence(
                    name,
                    present,
                    present ? "задан как Optional.of(...)" : "задан как Optional.empty()",
                    value,
                    names,
                    state);
        }
    }

    public static Boolean optionalFactory(Expression value, FlowState state) {
        if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return null;
        }
        String method = call.getNameAsString();
        if (!OPTIONAL_EMPTY.equals(method) && !OPTIONAL_OF.equals(method)) {
            return null;
        }
        Expression scope = call.getScope().get();
        if (key(scope, state) != null
                || !(OPTIONAL.equals(scope.toString()) || "java.util.Optional".equals(scope.toString()))) {
            return null;
        }
        return OPTIONAL_OF.equals(method);
    }

    private SmtFormula.Comparison predicate(Expression expr, FlowState state) {
        if (expr instanceof NameExpr n) {
            return state.versions.condition(n.getNameAsString());
        }
        if (expr instanceof MethodCallExpr call) {
            return state.versions.resolve(callPredicates.get(call));
        }
        if (expr instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            SmtFormula.Comparison inner = predicate(unwrap(u.getExpression()), state);
            return inner == null ? null : new SmtFormula.Comparison(inner.left(), negate(inner.op()), inner.right());
        }
        if (!(expr instanceof BinaryExpr b)
                || !isLogical(b)
                || b.getOperator() == BinaryExpr.Operator.AND
                || b.getOperator() == BinaryExpr.Operator.OR) {
            return null;
        }
        Fact fact = formulas.comparison(b, b.getOperator(), primitiveTypes);
        return fact == null ? null : state.versions.resolve((SmtFormula.Comparison) fact.condition());
    }

    private boolean symbolic() {
        return smt != null && smt.enabled() && silent == 0 && lambdaDepth == 0;
    }

    public Proof checkFailure(FlowState state, Fact goal, Node site) {
        return goal == null ? Proof.UNKNOWN : smt.prove(currentMethod, state, goal, site, SmtBudget.Priority.RUNTIME_ERROR);
    }

    private Proof prove(FlowState state, Fact goal) {
        return goal == null ? Proof.UNKNOWN : smt.prove(currentMethod, state, goal);
    }

    private void bind(String name, Expression initializer, FlowState state) {
        Expression source = unwrap(initializer);
        if (symbolic()
                && primitiveTypes.containsKey(name)
                && state.get(name).numeric()
                && !(source instanceof LiteralExpr)) {
            state.smt = state.smt.assume(formulas.definition(name, source, primitiveTypes));
        }
        if ((source instanceof BinaryExpr || source instanceof NameExpr) && primitiveTypes.containsKey(name)) {
            ranges.computed(name);
        }
        if (primitiveTypes.containsKey(name) || state.get(name).isNull()) {
            return;
        }
        String original = heapName(source, state);
        if (source instanceof MethodCallExpr call) {
            if (arrays.bind(name, call, state)) {
                return;
            }
            FlowSummary summary = lastSummaries.get(call);
            int index = summary == null ? -1 : summary.returned().param();
            if (index >= 0 && index < call.getArguments().size() && !changedLater(call, index, state)) {
                original = key(call.getArgument(index), state);
            }
        }
        if (source instanceof ConditionalExpr choice
                && state.heap.choice(
                        name, heapName(choice.getThenExpr(), state), heapName(choice.getElseExpr(), state))) {
            return;
        }
        if (original != null) {
            if ("String".equals(declaredTypes.get(name))) {
                if (state.hasFacts()) {
                    StringIndexBounds.copyLength(state, original, name);
                }
                if (!name.startsWith(THIS) && !original.startsWith(THIS) && "String".equals(declaredTypes.get(original))) {
                    state.paths.assume(name + ".length", BinaryExpr.Operator.EQUALS, original + ".length");
                }
            }
            state.heap.alias(name, original);
            return;
        }
        String type = source instanceof ObjectCreationExpr creation
                        && creation.getAnonymousClassBody().isEmpty()
                ? creation.getType().getNameAsString()
                : null;
        if (source instanceof ArrayCreationExpr array) {
            type = ArrayContents.type(array);
        }
        if (source instanceof ArrayInitializerExpr) {
            type = declaredTypes.get(name);
        }
        Builder builder = builders.get(source);
        if (builder != null && builder.built) {
            type = builder.owner.getNameAsString();
        }
        Sequence items = sequenceOf(source, state);
        if (JdkSequences.bindView(name, source, items, state, arrays)) {
            return;
        }
        state.heap.allocate(name, type, -1, items);
        if (source.isObjectCreationExpr() || source.isArrayCreationExpr() || source.isArrayInitializerExpr()) {
            state.heap.fresh(name);
        }
        Map<String, FlowValue> initialFields = constructed.get(source);
        if (initialFields != null) {
            initialFields.forEach(
                    (field, value) -> state.heap.seed(name, field, convert(value, cellType(name, field, state))));
        }
        if (source instanceof ArrayInitializerExpr init) {
            initialize(name, init, state);
        }
        if (source instanceof ArrayCreationExpr array) {
            if (array.getInitializer().isPresent()) {
                initialize(name, array.getInitializer().get(), state);
            } else {
                FlowValue zero = ArrayContents.initialValue(array);
                int count = (int) Math.min(state.get(name).length(), HeapState.MAX_PROPERTIES);
                if (count > 0) {
                    state.heap.writeArray(name, 0, Collections.nCopies(count, HeapState.Cell.scalar(zero)), false);
                }
            }
        }
        if (builder != null && builder.built) {
            builder.fields.forEach((field, value) -> state.heap.write(name, field, value));
        }
    }

    private Sequence sequenceOf(Expression expression, FlowState state) {
        Expression value = unwrap(expression);
        String name = key(value, state);
        return name != null ? state.heap.sequence(name) : sequences.get(value);
    }

    private void rememberCopy(String name, Expression source, FlowState state) {
        httpBodies.remember(name, unwrap(source), state);
        if (primitiveTypes.containsKey(name) && state.get(name).numeric()) {
            state.paths.assume(name, BinaryExpr.Operator.EQUALS, symbol(source, state));
        }
        if (bytecode != null && !name.startsWith(THIS)
                && state.get(name).nullness() == FlowValue.Nullness.MAYBE_NULL
                && unwrap(source) instanceof MethodCallExpr call
                && state.get(name).origin() == call && stableLibraryRead(call)
                && !FlowAccesses.namesIn(call).contains(name)) {
            state.rememberReadCopy(readExpression(call), name);
        }
    }

    // boolean isOwner = user != null && user.isOwner(): под условием if (isOwner) переменная user не null.
    // Запоминаем, что о каких переменных известно при истинном и при ложном значении флага
    private void correlateFlag(String flag, Expression value, FlowState state) {
        Expression condition = unwrap(value);
        if (!BOOLEAN_TYPE.equals(primitiveTypes.get(flag))) {
            return;
        }
        if (condition instanceof NameExpr name && BOOLEAN_TYPE.equals(primitiveTypes.get(name.getNameAsString()))) {
            state.copyFlag(name.getNameAsString(), flag);
            return;
        }
        boolean isCondition = condition instanceof InstanceOfExpr
                || condition instanceof BinaryExpr binary && isLogical(binary)
                || condition instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
        Branches branches = lastCondition;
        if (!isCondition
                || branches == null
                || branches.whenTrue() == null
                || branches.whenFalse() == null) {
            return;
        }
        state.paths.rememberTests(flag, true, branches.whenTrue().paths);
        state.paths.rememberTests(flag, false, branches.whenFalse().paths);
        if (symbolic() && !flag.startsWith(THIS)) {
            // Сохраняем связь флага с ветками, в том числе для составного предиката.
            SmtPath yes =
                    branches.whenTrue().smt.forget(flag).assume(SmtFormula.flag(flag, SmtFormula.Kind.FLAG, true));
            SmtPath no =
                    branches.whenFalse().smt.forget(flag).assume(SmtFormula.flag(flag, SmtFormula.Kind.FLAG, false));
            state.smt = yes.join(no, true);
        }
        for (String name : new ArrayList<>(state.names())) {
            FlowValue whenTrue = branches.whenTrue().get(name);
            FlowValue whenFalse = branches.whenFalse().get(name);
            if (whenTrue != null
                    && whenFalse != null
                    && whenTrue.numeric()
                    && whenFalse.numeric()
                    && !whenTrue.range().equals(whenFalse.range())) {
                state.paths.remember(flag, IntegralRange.constant(1, false), name, whenTrue);
                state.paths.remember(flag, IntegralRange.constant(0, false), name, whenFalse);
            }
            if (name.equals(flag) || whenTrue == null || whenFalse == null
                    || whenTrue.nullness() == whenFalse.nullness()) {
                continue;
            }
            if (whenTrue.isNotNull() || whenTrue.isNull()) {
                state.correlate(new FlowState.Correlation(name, flag, true, whenTrue, Set.of(flag)));
            }
            if (whenFalse.isNotNull() || whenFalse.isNull()) {
                state.correlate(new FlowState.Correlation(name, flag, false, whenFalse, Set.of(flag)));
            }
        }
    }

    private void rememberType(String name, Type type) {
        String typeName = declaredType(type);
        declaredTypes.put(name, typeName);
        if (type.isPrimitiveType()) {
            primitiveTypes.put(name, typeName);
        } else {
            primitiveTypes.remove(name);
        }
    }

    private void inferType(String name, Expression initializer, FlowState state) {
        FlowValue value = state.get(name);
        if (value != null && value.fp() != null) {
            primitiveTypes.put(name, value.fp().single() ? "float" : "double");
            return;
        }
        if (value == null || !value.numeric()) {
            return;
        }
        Expression source = unwrap(initializer);
        String copy = key(source, state);
        if (source instanceof CastExpr cast && cast.getType().isPrimitiveType()) {
            rememberType(name, cast.getType());
        } else if (copy != null && primitiveTypes.containsKey(copy)) {
            primitiveTypes.put(name, primitiveTypes.get(copy));
        } else if (source.isBooleanLiteralExpr()
                || source.isInstanceOfExpr()
                || source instanceof BinaryExpr binary && isLogical(binary)
                || source instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            primitiveTypes.put(name, BOOLEAN_TYPE);
        } else {
            primitiveTypes.put(
                    name, source.isCharLiteralExpr() ? "char" : value.range().wide() ? "long" : "int");
        }
    }

    // Значение, о котором известен только тип: у чисел это полный диапазон, у boolean - false либо true

    // Значение в том виде, в каком оно хранится в переменной: число остается числом, даже если
    // справа стоит вызов с неизвестным результатом; у null запоминается место присваивания
    private FlowValue assigned(String name, FlowValue value, Node place) {
        String type = primitiveTypes.getOrDefault(name, "");
        if (BOOLEAN_TYPE.equals(type) && !value.numeric()) {
            return FlowValue.bool();
        }
        if (value.isNull() && value.origin() instanceof NullLiteralExpr) {
            return value.withReason("переменной присвоен null", place);
        }
        return convert(value, type);
    }

    private String cellType(String owner, String property, FlowState state) {
        String type = state.heap.runtimeType(owner);
        if (type == null) {
            type = declaredTypes.get(owner);
        }
        if (type == null) {
            return "";
        }
        if (property.startsWith("[")) {
            return type.endsWith("[]") ? type.substring(0, type.length() - 2) : "";
        }
        FieldDeclaration field = host.field(type, property).orElse(null);
        if (field == null) {
            return "";
        }
        if (field.isVolatile() || field.isStatic()) {
            return "volatile";
        }
        return field.getElementType().asString();
    }

    private void initialize(String name, ArrayInitializerExpr init, FlowState state) {
        String type = cellType(name, "[0]", state);
        List<Element> elements = arrays.elements(init);
        if (elements == null) {
            return;
        }
        List<HeapState.Cell> values = new ArrayList<>(elements.size());
        for (Element item : elements) {
            FlowValue value = convert(item.value(), type);
            SmtFormula.Term term = type.isEmpty() ? item.term() : SymbolicSummary.cast(type, item.term());
            values.add(state.heap.element(value, term, item.alias()));
        }
        state.heap.writeArray(name, 0, values, false);
    }

    private SmtFormula.Term storedTerm(Expression source, FlowValue value, FlowState state) {
        return symbolic() && value.numeric() ? state.versions.resolve(formulas.read(source, primitiveTypes)) : null;
    }

    private FlowValue readCell(Expression access, String owner, String property, FlowState state) {
        formulas.known.remove(access);
        if (owner == null || property == null) {
            return FlowValue.unknown();
        }
        FlowValue value = state.heap.property(owner, property);
        if (value == null) {
            return FlowValue.unknown();
        }
        if (symbolic() && value.numeric()) {
            SmtFormula.Term term = state.heap.expression(owner, property, state.versions);
            if (term != null) {
                formulas.known.put(access, term);
            }
        }
        return value;
    }

    private FlowValue writeCell(AssignExpr assignment, String owner, String property, FlowState state) {
        Expression source = unwrap(assignment.getValue());
        FlowValue value = evaluate(source, state);
        if (owner == null) {
            return value;
        }
        state.forgetObservations(owner);
        String destination = property == null ? "" : cellType(owner, property, state);
        if ("volatile".equals(destination)) {
            state.heap.write(owner, property, FlowValue.unknown());
            return value;
        }
        value = convert(value, destination);
        if (property == null || source.findFirst(AssignExpr.class).isPresent()) {
            state.heap.invalidate(owner);
        } else if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
            state.heap.write(owner, property, FlowValue.unknown());
            return FlowValue.unknown();
        } else {
            String alias = value.numeric() || value.fp() != null || value.isNull() ? null : heapName(source, state);
            String type = source instanceof ObjectCreationExpr creation
                            && creation.getAnonymousClassBody().isEmpty()
                    ? creation.getType().getNameAsString()
                    : null;
            SmtFormula.Term term = storedTerm(source, value, state);
            if (!destination.isEmpty()) {
                term = SymbolicSummary.cast(destination, term);
            }
            state.heap.store(owner, property, value, term, alias, type);
        }
        return value;
    }

    private FlowValue evaluateAssignment(AssignExpr assignment, FlowState state) {
        Expression target = assignment.getTarget();
        String name = key(target, state);
        // Поле унаследованного класса может отсутствовать среди объявлений текущего файла.
        if (state.hasFacts() && (name != null && name.startsWith(THIS)
                || name == null && (target instanceof NameExpr
                || target instanceof FieldAccessExpr access && access.getScope().isThisExpr()))) {
            state.forgetObservations("this");
        }
        if (name == null) {
            if (target instanceof ArrayAccessExpr access) {
                evaluateArrayAccess(access, state);
                return writeCell(assignment, heapName(access.getName(), state), indexes.get(access), state);
            }
            if (target instanceof FieldAccessExpr access) {
                String owner = heapName(access.getScope(), state);
                dereference(access.getScope(), evaluate(access.getScope(), state), access, state);
                return writeCell(assignment, owner, access.getNameAsString(), state);
            }
            if (!(target instanceof NameExpr)) {
                evaluate(target, state);
            }
            return evaluate(assignment.getValue(), state);
        }

        mutatesFields |= name.startsWith(THIS);
        if (assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && unwrap(assignment.getValue()) instanceof ConditionalExpr conditional) {
            return evaluateConditional(conditional, state, name);
        }
        FlowValue current = state.get(name);
        if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
            checkUnboxing(target, current);
        }
        FlowValue value = evaluate(assignment.getValue(), state);
        FlowValue result;
        if (assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            result = assigned(name, value, assignment);
        } else {
            BinaryExpr.Operator operator =
                    assignment.getOperator().toBinaryOperator().orElse(null);
            result = operator == null ? FlowValue.unknown() : arithmetic(operator, current, value, assignment, state);
            result = assigned(name, result, assignment);
        }
        SmtFormula.Term version = null;
        SmtFormula.Comparison test = null;
        if (symbolic() && primitiveTypes.containsKey(name) && !name.startsWith(THIS)) {
            if (BOOLEAN_TYPE.equals(primitiveTypes.get(name))) {
                if (assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
                    test = predicate(unwrap(assignment.getValue()), state);
                }
            } else {
                version = state.versions.resolve(formulas.read(assignment.getValue(), primitiveTypes));
                if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                    SmtFormula.Term previous = state.versions.get(name);
                    Operator operator =
                            assignment.getOperator().toBinaryOperator().orElse(null);
                    version = previous == null || version == null || operator == null
                            ? null
                            : new SmtFormula.Operation(previous, operator, version);
                }
                version = SymbolicSummary.cast(primitiveTypes.get(name), version);
            }
        }
        Congruence residue = result.numeric() && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                ? Congruence.read(formulas.read(assignment.getValue(), primitiveTypes), state)
                : null;
        state.assign(name, result);
        if (residue != null) {
            residue.store(name, state);
        }
        state.versions.define(name, version);
        state.versions.defineTest(name, test);
        if (assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            bind(name, assignment.getValue(), state);
            rememberCopy(name, assignment.getValue(), state);
            correlateFlag(name, assignment.getValue(), state);
        }
        return result;
    }

    private FlowValue convert(FlowValue value, String type) {
        if (INTEGRAL_TYPES.contains(type)) {
            if (value.fp() != null && value.fp().exact() != null) {
                double d = value.fp().exact();
                boolean wide = "long".equals(type);
                return FlowValue.number(
                        IntegralRange.constant(wide ? (long) d : (int) d, wide).cast(type));
            }
            return value.numeric()
                    ? value.withRange(value.range().cast(type))
                    : FlowValue.number(IntegralRange.type(type));
        }
        if (FloatingValue.supports(type)) {
            return FlowValue.floating(FloatingValue.convert(value, "float".equals(type)));
        }
        return value;
    }

    private FlowValue evaluateUnary(UnaryExpr unary, FlowState state) {
        Expression inner = unary.getExpression();
        switch (unary.getOperator()) {
            case LOGICAL_COMPLEMENT:
                return evaluateCondition(unary, state);
            case MINUS: {
                FlowValue value = evaluate(inner, state);
                if (value.fp() != null) {
                    return FlowValue.floating(value.fp().negate());
                }
                return value.numeric()
                        ? FlowValue.number(
                                IntegralRange.constant(0, false).arithmetic(BinaryExpr.Operator.MINUS, value.range()))
                        : value;
            }
            case PLUS:
                return evaluate(inner, state);
            case PREFIX_INCREMENT:
            case POSTFIX_INCREMENT:
                return increment(unary, inner, 1, state);
            case PREFIX_DECREMENT:
            case POSTFIX_DECREMENT:
                return increment(unary, inner, -1, state);
            default:
                FlowValue value = evaluate(inner, state);
                return value.numeric()
                        ? FlowValue.number(
                                value.range().arithmetic(BinaryExpr.Operator.XOR, IntegralRange.constant(-1, false)))
                        : value;
        }
    }

    private FlowValue increment(UnaryExpr unary, Expression target, int delta, FlowState state) {
        FlowValue before = evaluate(target, state);
        String name = key(target, state);
        if (name == null) {
            if (target instanceof ArrayAccessExpr array) {
                String owner = heapName(array.getName(), state);
                if (owner != null) {
                    state.forgetFactsOf(owner);
                }
            } else if (target instanceof FieldAccessExpr field) {
                String owner = heapName(field.getScope(), state);
                if (owner != null) {
                    state.heap.write(owner, field.getNameAsString(), FlowValue.unknown());
                }
            }
        }
        if (name != null && before.fp() != null) {
            FlowValue after = FlowValue.floating(
                    FloatingValue.arithmetic(before, BinaryExpr.Operator.PLUS, FlowValue.number(delta, delta)));
            mutatesFields |= name.startsWith(THIS);
            state.assign(name, after);
            return unary.isPostfix() ? before : after;
        }
        if (name == null || !before.numeric()) {
            return before.numeric() ? FlowValue.anyNumber() : FlowValue.unknown();
        }
        FlowValue after = assigned(
                name,
                FlowValue.number(
                        before.range().arithmetic(BinaryExpr.Operator.PLUS, IntegralRange.constant(delta, false))),
                unary);
        mutatesFields |= name.startsWith(THIS);
        SmtFormula.Term previous = state.versions.get(name);
        state.assign(name, primitiveTypes.containsKey(name) ? after : FlowValue.unknown());
        if (symbolic() && previous != null) {
            state.versions.define(
                    name,
                    SymbolicSummary.cast(
                            primitiveTypes.get(name),
                            new SmtFormula.Operation(
                                    previous, BinaryExpr.Operator.PLUS, new SmtFormula.Literal(delta, false))));
        }
        return unary.isPostfix() ? before : after;
    }

    private boolean isLogical(BinaryExpr binary) {
        return switch (binary.getOperator()) {
            case AND, OR, EQUALS, NOT_EQUALS, LESS, LESS_EQUALS, GREATER, GREATER_EQUALS -> true;
            default -> false;
        };
    }

    // Условие вне if - в return, в присваивании, в аргументе: обе ветки сливаются, а результат известен,
    // если одна из них невозможна
    private FlowValue evaluateCondition(Expression condition, FlowState state) {
        Branches branches = branch(condition, state.copy());
        lastCondition = branches;
        FlowState joined = FlowState.join(branches.whenTrue(), branches.whenFalse());
        if (joined != null) {
            state.adopt(joined);
        }
        if (branches.whenFalse() == null) {
            return FlowValue.number(1, 1);
        }
        return branches.whenTrue() == null ? FlowValue.number(0, 0) : FlowValue.bool();
    }

    private FlowValue evaluateArithmetic(BinaryExpr binary, FlowState state) {
        FlowValue left = evaluate(binary.getLeft(), state);
        FlowValue right = evaluate(binary.getRight(), state);
        if (binary.getOperator() == BinaryExpr.Operator.PLUS
                && SequenceOps.text(left) != null
                && SequenceOps.text(right) != null) {
            return SequenceOps.string(SequenceOps.text(left) + SequenceOps.text(right));
        }
        BinaryExpr.Operator operation = binary.getOperator();
        if (left.numeric() && right.numeric()
                && (operation == BinaryExpr.Operator.MINUS || operation == BinaryExpr.Operator.XOR
                        || (operation == BinaryExpr.Operator.REMAINDER || operation == BinaryExpr.Operator.DIVIDE)
                        && !right.range().contains(0))
                && !state.paths.allows(
                        symbol(binary.getLeft(), state),
                        BinaryExpr.Operator.NOT_EQUALS,
                        symbol(binary.getRight(), state))) {
            return FlowValue.number(IntegralRange.constant(
                    operation == BinaryExpr.Operator.DIVIDE ? 1 : 0, left.range().wide() || right.range().wide()));
        }
        if (binary.getOperator() == BinaryExpr.Operator.REMAINDER
                && right.isConstant()
                && left.numeric()
                && !left.isConstant()) {
            Congruence residue = Congruence.read(formulas.read(binary.getLeft(), primitiveTypes), state);
            Long exact = residue.remainder(right.min(), left);
            if (exact != null) {
                return FlowValue.number(IntegralRange.constant(
                        exact, left.range().wide() || right.range().wide()));
            }
        }
        if (symbolic()
                && (binary.getOperator() == BinaryExpr.Operator.DIVIDE
                        || binary.getOperator() == BinaryExpr.Operator.REMAINDER)) {
            Expression divisor = binary.getRight();
            if (right.fp() != null
                    && right.fp().exact() == null
                    && (left.fp() != null || left.numeric())
                    && smt.violation(currentMethod, binary, true) == Verdict.ALWAYS) {
                FlowValue unknown =
                        FlowValue.floating(FloatingValue.unknown(right.fp().single() ? "float" : "double"));
                FlowValue zero =
                        FlowValue.floating(FloatingValue.of(0, right.fp().single()));
                return floatingResult(
                        binary, FloatingValue.arithmetic(unknown, binary.getOperator(), zero), left, right);
            }
            if (left.numeric()
                    && right.fp() == null
                    && !right.isConstant()
                    && (divisor.findFirst(ArrayAccessExpr.class).isPresent()
                            || divisor.findFirst(MethodCallExpr.class, c -> Set.of(
                                                    "length", "indexOf", "get", "getOrDefault", "size")
                                            .contains(c.getNameAsString()))
                                    .isPresent())
                    && smt.violation(currentMethod, binary, false) == Verdict.ALWAYS) {
                right = FlowValue.number(0, 0);
            }
        }
        FlowValue result = arithmetic(binary.getOperator(), left, right, binary, state);
        if (result.numeric() && !result.isConstant() && !state.alternatives.arms().isEmpty()) {
            IntegralRange combined = state.alternatives.evaluate(formulas.read(binary, primitiveTypes));
            if (combined != null) {
                IntegralRange narrowed = result.range().intersect(combined);
                if (narrowed != null) {
                    return result.withRange(narrowed);
                }
            }
        }
        return result;
    }

    private FlowValue arithmetic(
            BinaryExpr.Operator operator, FlowValue left, FlowValue right, Node place, FlowState state) {
        if ((left.fp() != null || right.fp() != null)
                && (left.numeric() || left.fp() != null)
                && (right.numeric() || right.fp() != null)) {
            FloatingValue result = FloatingValue.arithmetic(left, operator, right);
            return floatingResult(place, result, left, right);
        }
        if (!left.numeric() || !right.numeric()) {
            // Сложение со строкой либо число неизвестного вида: результат в любом случае не null
            return FlowValue.notNull("результат выражения", place);
        }
        boolean division = operator == BinaryExpr.Operator.DIVIDE || operator == BinaryExpr.Operator.REMAINDER;
        Proof zero = Proof.UNKNOWN;
        if (division && symbolic() && !right.isConstant() && right.range().contains(0)) {
            Expression divisor = place instanceof BinaryExpr b ? b.getRight() : ((AssignExpr) place).getValue();
            zero = checkFailure(state, formulas.divisor(divisor, primitiveTypes), place);
            if (zero.verdict() == Verdict.NEVER) {
                right = right.withRange(right.range().excluding(0));
            }
        }
        if (division
                && !right.isConstant()
                && right.range().contains(0)
                && zero.verdict() == Verdict.UNKNOWN
                && !state.linear.rows().isEmpty()) {
            Expression expr = place instanceof BinaryExpr b ? b.getRight() : ((AssignExpr) place).getValue();
            Fact fact = formulas.divisor(expr, primitiveTypes);
            if (fact != null
                    && state.linear.classify(
                                    (SmtFormula.Comparison) fact.condition(), BinaryExpr.Operator.NOT_EQUALS, state)
                            == Verdict.ALWAYS) {
                right = right.withRange(0, 0);
            }
        }
        if (division && (right.isConstant(0) || zero.verdict() == Verdict.ALWAYS)) {
            if (lambdaDepth == 0) {
                (exceptions == null ? escaping : exceptions).add("ArithmeticException", state);
            }
            if (exceptions != null && lambdaDepth == 0) {
                terminate("деление на ноль");
            }
            report(
                    FlowAnalysis.Kind.DIVISION_BY_ZERO,
                    place,
                    "Делитель здесь всегда равен нулю. Проверьте его перед операцией, чтобы избежать ArithmeticException"
                            + (zero.verdict() == Verdict.ALWAYS ? ". " + zero.explanation() + "." : ""),
                    null,
                    right.origin());
        }
        return FlowValue.number(left.range().arithmetic(operator, right.range()));
    }

    // Сохраняем результат в каждой ветке до слияния, чтобы связать его с условием выбора.
    private FlowValue evaluateConditional(ConditionalExpr conditional, FlowState state, String destination) {
        Branches branches = branch(conditional.getCondition(), state.copy());
        boolean stopped = terminated;
        conditionDepth++;
        FlowValue thenValue =
                branches.whenTrue() == null ? null : evaluate(conditional.getThenExpr(), branches.whenTrue());
        if (terminated) {
            thenValue = null;
        }
        terminated = stopped;
        FlowValue elseValue =
                branches.whenFalse() == null ? null : evaluate(conditional.getElseExpr(), branches.whenFalse());
        if (terminated) {
            elseValue = null;
        }
        terminated = thenValue == null && elseValue == null;
        conditionDepth--;
        if (destination != null) {
            if (thenValue != null) {
                thenValue = assigned(destination, thenValue, conditional.getThenExpr());
                branches.whenTrue().assign(destination, thenValue);
                bind(destination, conditional.getThenExpr(), branches.whenTrue());
            }
            if (elseValue != null) {
                elseValue = assigned(destination, elseValue, conditional.getElseExpr());
                branches.whenFalse().assign(destination, elseValue);
                bind(destination, conditional.getElseExpr(), branches.whenFalse());
            }
        }

        FlowState joined = FlowState.join(
                thenValue == null ? null : branches.whenTrue(), elseValue == null ? null : branches.whenFalse());
        if (joined != null) {
            state.adopt(joined);
        }
        if (thenValue == null) {
            return elseValue == null ? FlowValue.unknown() : elseValue;
        }
        return elseValue == null ? thenValue : thenValue.join(elseValue);
    }

    private FlowValue floatingResult(Node place, FloatingValue result, FlowValue left, FlowValue right) {
        if (result.nonFinite()
                && (left.fp() == null || !left.fp().nonFinite())
                && (right.fp() == null || !right.fp().nonFinite())) {
            Node parent = place.getParentNode().orElse(null);
            while (parent instanceof EnclosedExpr) {
                parent = parent.getParentNode().orElse(null);
            }
            boolean checked = parent instanceof MethodCallExpr call && floatingCheck(call) != 0;
            if (!checked) {
                report(
                        FlowAnalysis.Kind.NON_FINITE_ARITHMETIC,
                        place,
                        "Результат выражения '"
                                + snippet(place)
                                + "' всегда "
                                + result.description()
                                + ". Проверьте аргументы и диапазон вычисления",
                        Confidence.CONFIRMED);
            }
        }
        return FlowValue.floating(result);
    }

    public int floatingCheck(MethodCallExpr call) {
        if (call.getArguments().size() != 1 || call.getScope().isEmpty()) {
            return 0;
        }
        return FloatingValue.check(expressionText.typeName(call.getScope().get()), call.getNameAsString());
    }

    private FlowValue numericLimit(FieldAccessExpr access, FlowState state) {
        String name = access.getNameAsString();
        if (!"MIN_VALUE".equals(name) && !"MAX_VALUE".equals(name) || key(access.getScope(), state) != null) {
            return null;
        }
        IntegralRange limit = IntegralRange.limit(access.getScope().toString(), name);
        return limit == null ? null : FlowValue.number(limit);
    }

    private FlowValue evaluateFieldAccess(FieldAccessExpr access, FlowState state) {
        if (key(access.getScope(), state) == null) {
            FloatingValue constant = FloatingValue.constant(access.getScope().toString(), access.getNameAsString());
            if (constant != null) {
                return FlowValue.floating(constant);
            }
        }
        FlowValue limit = numericLimit(access, state);
        if (limit != null) {
            return limit;
        }
        String field = key(access, state);
        if (field != null) {
            return state.get(field);
        }
        Expression scope = access.getScope();
        FlowValue owner = evaluate(scope, state);
        dereference(scope, owner, access, state);
        if (LENGTH.equals(access.getNameAsString())) {
            if (owner.length() != FlowValue.NO_LENGTH) {
                return FlowValue.number(owner.length(), owner.length());
            }
            String array = key(scope, state);
            FlowValue length = array == null ? null : state.fact(array + ".length");
            return length != null && length.numeric() ? length : FlowValue.number(0, FlowValue.MAX);
        }
        String receiver = heapName(scope, state);
        return known(access, readCell(access, receiver, access.getNameAsString(), state), state);
    }

    private FlowValue evaluateArrayAccess(ArrayAccessExpr access, FlowState state) {
        FlowValue array = evaluate(access.getName(), state);
        dereference(access.getName(), array, access, state);
        String name = key(access.getName(), state);
        FlowValue length = name == null ? null : state.fact(name + ".length");
        FlowValue index = evaluate(access.getIndex(), state);
        if (name != null
                && !state.paths.allows(symbol(access.getIndex(), state), BinaryExpr.Operator.LESS, name + ".length")) {
            report(
                    FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS,
                    access,
                    "По условиям этой ветки индекс не меньше длины массива " + snippet(access.getName()),
                    Confidence.CONFIRMED,
                    index.origin());
        } else if (length != null && length.numeric() && index.numeric() && index.min() >= length.max()) {
            report(
                    FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS,
                    access,
                    "Индекс не меньше " + index.min() + ", а длина массива не превышает " + length.max(),
                    Confidence.CONFIRMED,
                    index.origin());
        } else {
            if (!checkSymbolicIndex(access.getIndex(), index, array.length(), name, access, state)) {
                Verdict theory = symbolic()
                                && (access.getIndex()
                                                .findFirst(ArrayAccessExpr.class)
                                                .isPresent()
                                        || !index.isConstant()
                                                && access.getIndex().isNameExpr()
                                                && currentMethod != null
                                                && currentMethod
                                                        .getParameterByName(access.getIndex()
                                                                .toString())
                                                        .isEmpty())
                        ? smt.violation(currentMethod, access, false)
                        : Verdict.UNKNOWN;
                if (theory == Verdict.ALWAYS) {
                    report(
                            FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS,
                            access,
                            "С учётом записей в массив индекс всегда выходит за его границы",
                            Confidence.CONFIRMED);
                } else if (theory == Verdict.UNKNOWN) {
                    checkIndex(index, array.length(), access);
                }
            }
        }
        String cell = index.isConstant() && index.min() >= 0 ? "[" + index.min() + "]" : null;
        indexes.put(access, cell);
        String owner = heapName(access.getName(), state);
        if (owner == null && array.length() != FlowValue.NO_LENGTH) {
            formulas.known.remove(access);
            return arrays.element(access.getName(), state, index, array.length());
        }
        if (cell != null && (array.length() < 0 || index.min() < array.length())) {
            return readCell(access, owner, cell, state);
        }
        formulas.known.remove(access);
        if (owner == null
                || !index.numeric()
                || array.length() < 0
                || index.min() < 0
                || index.max() >= array.length()
                || index.max() - index.min() >= HeapState.MAX_PROPERTIES) {
            return FlowValue.unknown();
        }
        return ArrayContents.range(state, owner, index);
    }

    private boolean checkSymbolicIndex(
            Expression expr, FlowValue index, long length, String array, Node place, FlowState state) {
        if (!symbolic()
                || !index.numeric()
                || index.range().wide()
                || index.isConstant()
                || index.min() >= 0 && index.max() < length) {
            return false;
        }
        Proof safe = checkFailure(state, formulas.inBounds(expr, length, array, primitiveTypes), place);
        if (safe.verdict() == Verdict.NEVER) {
            String subject = place instanceof ArrayAccessExpr ? "массива" : "списка";
            report(
                    FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS,
                    place,
                    "Индекс '" + snippet(expr) + "' всегда выходит за границы " + subject + " на этом пути. "
                            + safe.explanation() + ".",
                    Confidence.CONFIRMED);
        }
        return safe.verdict() != Verdict.UNKNOWN;
    }

    public void checkIndex(FlowValue index, long length, Node place) {
        // Проверка диапазона не уточняет состояние. В проходе для построения сводки не ищем защиты в AST.
        if (canReport()) {
            IndexBounds.violation(index, length, place).ifPresent(findings::add);
        }
    }

    private FlowValue evaluateArrayCreation(ArrayCreationExpr creation, FlowState state) {
        if (creation.getInitializer().isPresent()) {
            return evaluate(creation.getInitializer().get(), state).withReason("массив создан", creation);
        }
        long length = FlowValue.NO_LENGTH;
        for (int level = 0; level < creation.getLevels().size(); level++) {
            Optional<Expression> dimension = creation.getLevels().get(level).getDimension();
            if (dimension.isPresent()) {
                FlowValue size = evaluate(dimension.get(), state);
                if (level == 0 && size.isConstant() && size.min() >= 0) {
                    length = size.min();
                }
            }
        }
        return FlowValue.array(length, creation);
    }

    // Захваченные переменные неизменны, поэтому внутри лямбды о них известно то же, что и снаружи.
    // Что лямбда узнала сама (проверки, обращения), наружу не выходит: неизвестно, когда она выполнится
    private void evaluateLambda(LambdaExpr lambda, FlowState state, Sequence elements) {
        // Объекты, с которыми лямбда работает, она может изменить - когда именно, неизвестно
        forgetTouched(lambda, state);
        FlowState inner = state.copy();
        // Лямбда выполнится неизвестно когда: поля к тому времени могут измениться
        flushFields(inner);
        lambda.getParameters().forEach(parameter -> inner.assign(parameter.getNameAsString(), FlowValue.unknown()));
        if (lambda.getParameters().size() == 1) {
            bindElements(lambda.getParameter(0).getNameAsString(), elements, inner);
            StreamElementFacts.refine(lambda, inner);
        }
        int breaksBefore = breaks.size();
        boolean wasTerminated = terminated;
        boolean previousWrites = mutatesFields;
        Branches previousCondition = lastCondition;
        mutatesFields = false;
        conditionDepth++;
        lambdaDepth++;
        if (lambda.getBody() instanceof ExpressionStmt expression) {
            evaluate(expression.getExpression(), inner);
        } else {
            execute(lambda.getBody(), inner);
        }
        lambdaDepth--;
        conditionDepth--;
        // Optional.map(x -> update(x)) может выполнить update до следующего оператора.
        // Уточнения из тела остаются внутри, а прежние факты об изменяемых полях теряют силу.
        if (mutatesFields && lambda.getParentNode().orElse(null) instanceof MethodCallExpr) {
            flushFields(state);
        }
        mutatesFields |= previousWrites;
        lastCondition = previousCondition;
        terminated = wasTerminated;
        takeBreaks(breaksBefore, null);
    }

    private static final class SwitchResult {
        private FlowState exit;
        private FlowValue value;

        public void add(FlowValue next, FlowState state) {
            value = value == null ? next : value.join(next);
            exit = FlowState.join(exit, state);
        }
    }

    private SwitchResult switchResult;

    private FlowValue evaluateSwitch(SwitchExpr expression, FlowState state) {
        SwitchResult outer = switchResult;
        SwitchResult result = new SwitchResult();
        switchResult = result;
        boolean wasTerminated = terminated;
        switchBranches(expression.getSelector(), expression.getEntries(), expression, state, result);
        switchResult = outer;
        terminated = wasTerminated;
        if (result.exit != null) {
            state.adopt(result.exit);
            return result.value;
        }
        state.forget(accesses.assignedIn(expression), false, primitiveTypes);
        return FlowValue.unknown();
    }

    // ------------------------------------------------------------------------------------------------ вызовы

    private void bindElements(String name, Sequence source, FlowState state) {
        if (source == null || source.values().isEmpty()) {
            return;
        }
        List<FlowValue> items = source.values();
        if (items.stream().allMatch(item -> SequenceOps.text(item) != null)) {
            state.assign(name, FlowValue.notNull("строка из коллекции", null));
            state.heap.allocate(name, "String", -1, new Sequence(Sequence.Kind.STRINGS, items));
        } else if (items.stream().allMatch(FlowValue::numeric)) {
            state.assign(name, items.stream().reduce(FlowValue::join).orElseThrow());
        }
    }

    private SequenceOps.Result applyMapper(Expression fn, FlowValue element, FlowState state) {
        if (element != null
                && fn instanceof MethodReferenceExpr reference
                && (reference.getScope().toString().equals("java.util.Objects")
                || reference.getScope().toString().equals("Objects")
                && LibraryTypes.imported(reference, "java.util.Objects", "Objects"))) {
            if (!element.isNull() && !element.isNotNull()) {
                return null;
            }
            boolean positive = reference.getIdentifier().equals("nonNull");
            if (!positive && !reference.getIdentifier().equals("isNull")) {
                return null;
            }
            return SequenceOps.Result.scalar(
                    FlowValue.number(IntegralRange.constant(positive == element.isNotNull() ? 1 : 0, false)));
        }
        if (!(fn instanceof LambdaExpr lambda) || lambda.getParameters().size() != (element == null ? 0 : 1)) {
            return null;
        }
        return evaluateFunction(lambda, element, null, state);
    }

    public FlowValue combine(LambdaExpr lambda, FlowValue left, FlowValue right, FlowState state) {
        SequenceOps.Result result = evaluateFunction(lambda, left, right, state);
        return result == null ? null : result.scalar();
    }

    public SequenceOps.Result evaluateFunction(LambdaExpr lambda, FlowValue element, FlowValue next, FlowState state) {
        if (mappingDepth >= 3) {
            return null;
        }
        Expression body = StreamFunctions.returned(lambda);
        if (body == null || body.findFirst(AssignExpr.class).isPresent()
                || body.findFirst(UnaryExpr.class, change -> change.getOperator().name().contains("CREMENT")).isPresent()) {
            return null;
        }
        FlowState inner = state.copy();
        if (element != null) {
            inner.assign(lambda.getParameter(0).getNameAsString(), element);
        }
        if (next != null) {
            inner.assign(lambda.getParameter(1).getNameAsString(), next);
        }
        if (element == null
                || lambda.getParentNode()
                        .filter(n -> n instanceof MethodCallExpr call
                                && call.getNameAsString().endsWith("Async"))
                        .isPresent()) {
            flushFields(inner);
        }
        boolean previousStop = terminated;
        boolean previousWrites = mutatesFields;
        Branches previousCondition = lastCondition;
        mappingDepth++;
        lambdaDepth++;
        silent++;
        try {
            FlowValue answer = evaluate(body, inner);
            return terminated ? null : new SequenceOps.Result(answer, sequenceOf(body, inner));
        } finally {
            silent--;
            lambdaDepth--;
            mappingDepth--;
            terminated = previousStop;
            mutatesFields = previousWrites;
            lastCondition = previousCondition;
        }
    }

    private FlowValue builderCall(MethodCallExpr call, Expression scope, String method, List<FlowValue> args) {
        Builder previous = builders.get(scope);
        if (previous == null) {
            if (!"builder".equals(method) || !args.isEmpty() || !(scope instanceof NameExpr name)) {
                return null;
            }
            Optional<ClassOrInterfaceDeclaration> type = host.builderOwner(name.getNameAsString());
            if (type.isEmpty()) {
                return null;
            }
            Map<String, FlowValue> defaults = new HashMap<>();
            for (FieldDeclaration field : type.get().getFields()) {
                if (field.isStatic()
                        || field.getAnnotations().stream()
                                .noneMatch(a -> Set.of("Builder.Default", "lombok.Builder.Default")
                                        .contains(a.getNameAsString()))) {
                    continue;
                }
                for (VariableDeclarator v : field.getVariables()) {
                    if (v.getInitializer().orElse(null) instanceof LiteralExpr literal) {
                        defaults.put(
                                v.getNameAsString(),
                                literal.isNullLiteralExpr()
                                        ? FlowValue.nullValue("Lombok @Builder.Default", literal)
                                        : literalValue(literal));
                    }
                }
            }
            builders.put(call, new Builder(type.get(), Map.copyOf(defaults), false));
        } else if (previous.built) {
            if (!method.startsWith("get")
                    || method.length() < 4
                    || !args.isEmpty()
                    || !DeclaredMembers.of(previous.owner).methods(method).isEmpty()) {
                return null;
            }
            return previous.fields.get(java.beans.Introspector.decapitalize(method.substring(3)));
        } else if ("build".equals(method) && args.isEmpty()) {
            builders.put(call, new Builder(previous.owner, previous.fields, true));
        } else {
            if (args.size() != 1
                    || previous.fields.size() >= 32
                    || FlowFields.declaration(previous.owner, method)
                            .filter(f -> !f.isStatic())
                            .isEmpty()) {
                return null;
            }
            HashMap<String, FlowValue> values = new HashMap<>(previous.fields);
            values.put(method, args.getFirst());
            builders.put(call, new Builder(previous.owner, Map.copyOf(values), false));
        }
        return FlowValue.notNull("объект создан через Lombok @Builder", call);
    }

    public boolean invalidSelection(Sequence stream, MethodCallExpr call, FlowState state) {
        FlowValue selected = StreamReductions.selected(stream, call,
                (lambda, left, right) -> combine(lambda, left, right, state));
        String method = call.getNameAsString();
        if (selected != null && selected.isNull()) {
            if (!CodeContexts.handlesRuntimeFailure(call, "NullPointerException")) {
                String advice = method.equals("reduce")
                        ? "Проверьте элементы и результат функции свёртки"
                        : "Исключите null перед выбором элемента";
                report(FlowAnalysis.Kind.NULL_STREAM_ELEMENT, call,
                        "Результат " + method + "() равен null. При создании Optional возникает NullPointerException. "
                                + advice, null, selected.origin());
            }
            return true;
        }
        if (StreamReductions.concurrentRisk(stream, call)
                && !CodeContexts.handlesRuntimeFailure(call, "NullPointerException")) {
            Node origin = stream.values().stream().filter(FlowValue::isNull).findFirst().orElseThrow().origin();
            report(FlowAnalysis.Kind.PARALLEL_NULL_SELECTION, call,
                    "При параллельном " + method + "() одна из задач может выбрать null и выбросить "
                            + "NullPointerException до завершения остальных задач. "
                            + "Отфильтруйте null перед выбором элемента",
                    Confidence.SUSPICION, origin);
        }
        return false;
    }

    public void rememberSequence(MethodCallExpr call, FlowState state, String name, Sequence source, Sequence result) {
        if (result.stream()) {
            String method = call.getNameAsString();
            boolean switchesMode = method.equals("parallel") || method.equals("sequential");
            boolean parallel = switchesMode ? method.equals("parallel")
                    : method.equals("parallelStream") || source != null && source.parallel();
            result = result.withParallel(parallel);
            // parallel() и sequential() меняют режим всего конвейера даже при игнорировании результата.
            if (switchesMode && name != null && source != null && source.stream()) {
                state.heap.replaceSequence(name, result);
            }
        }
        sequences.put(call, result);
    }

    public FlowValue modeledCall(
            MethodCallExpr call, FlowState state, FlowValue owner, Sequence source, List<FlowValue> arguments) {
        FlowValue array = arrayOperations.evaluate(call, state, owner, source, arguments);
        if (array != null) {
            return array;
        }
        EmptyPredicates predicate = EmptyPredicates.resolve(call);
        if (predicate != EmptyPredicates.UNKNOWN) {
            Sequence argument = predicate.sizeTest() ? sequenceOf(call.getArgument(0), state) : null;
            return FlowEmptiness.evaluate(predicate, call, arguments, argument);
        }
        if (source == null) {
            Sequence created = JdkSequences.factory(call, arguments, state, arrays,
                    value -> sequenceOf(value, state));
            if (created != null) {
                sequences.put(call, created);
                return FlowValue.notNull("содержимое задано фабричным методом", call);
            }
        }
        IntegralRange integers = IntegerFunctions.result(call, arguments);
        if (integers != null) {
            if (randomInputs == null && RandomDraw.value(call) != null) {
                randomInputs = new LocalDefinitions(call);
            }
            return FlowValue.number(integers).withReason("диапазон результата " + call.getNameAsString() + "()", call);
        }
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            return null;
        }
        String method = call.getNameAsString();
        String name = key(scope, state);
        if (name != null
                && arguments.size() <= 1
                && Set.of("apply", "applyAsInt", "applyAsLong", "get", "getAsInt", "getAsLong", "test")
                        .contains(method)
                && ConstantOperations.stable(scope) instanceof LambdaExpr lambda
                && lambda.getExpressionBody()
                        .filter(body -> body.findFirst(MethodCallExpr.class).isEmpty()
                                && body.findFirst(
                                                UnaryExpr.class,
                                                u -> u.getOperator().name().contains("CREMENT"))
                                        .isEmpty())
                        .isPresent()) {
            SequenceOps.Result result = applyMapper(lambda, arguments.isEmpty() ? null : arguments.getFirst(), state);
            if (result != null) {
                return result.scalar();
            }
        }
        String ownerType = name == null ? expressionText.typeName(scope) : "";
        if (source == null
                && !ownerType.isEmpty()
                && method.equals("of")
                && Set.of("Map", "java.util.Map", "Set", "java.util.Set").contains(ownerType)) {
            Sequence map = Containers.factory(call, arguments);
            if (map != null) {
                sequences.put(call, map);
                return FlowValue.notNull(ownerType + ".of", call);
            }
        }
        if (source != null && (source.collection() || source.kind() == Sequence.Kind.MAP)) {
            boolean bulk = arguments.size() == 1 && Containers.isBulkOperation(method);
            Sequence other = bulk ? sequenceOf(call.getArgument(0), state) : null;
            Containers.Result change = source.queue() == null ? null : QueueOperations.apply(source, call, arguments, other);
            if (change == null) {
                change = bulk ? Containers.applyBulk(source, method, other) : Containers.apply(source, call, arguments);
            }
            if (change != null) {
                if (change.modified() && name != null) {
                    boolean arrayView = method.equals("set") && arguments.size() == 2
                            && arguments.getFirst().isConstant()
                            && state.heap.writeThroughView(name, (int) arguments.getFirst().min(), arguments.getLast());
                    if (!arrayView) {
                        state.heap.replaceSequence(name, change.next());
                    }
                    int count = change.next().values().size();
                    FlowValue size = FlowValue.number(count, count).withReason("размер после " + method + "()", call);
                    state.forgetObservations(name);
                    for (String alias : state.heap.aliases(name, true)) {
                        learnSize(alias, size, Set.of(alias), state);
                    }
                }
                return method.equals("isEmpty") || method.equals("contains")
                                || method.equals("containsKey") || method.equals("containsAll")
                        ? change.value().withReason("содержимое известно", call)
                        : change.value();
            }
            if (source.kind() == Sequence.Kind.MAP) {
                return null;
            }
        }
        if (!ownerType.isEmpty()) {
            FlowValue contract = LibraryContracts.evaluate(call, ownerType, arguments);
            if (contract != null) {
                return contract;
            }
            boolean future = method.equals("supplyAsync")
                    && Set.of("CompletableFuture", "java.util.concurrent.CompletableFuture")
                            .contains(ownerType);
            boolean mono = Set.of("fromSupplier", "fromCallable").contains(method)
                    && Set.of("Mono", "reactor.core.publisher.Mono").contains(ownerType);
            if ((future || mono) && !arguments.isEmpty()) {
                SequenceOps.Result mapped = applyMapper(call.getArgument(0), null, state);
                if (mapped != null
                        && (mapped.scalar().numeric()
                                || mapped.scalar().isNull()
                                || mapped.scalar().fp() != null)) {
                    List<FlowValue> values =
                            mono && mapped.scalar().isNull() ? List.<FlowValue>of() : List.of(mapped.scalar());
                    sequences.put(call, new Sequence(future ? Sequence.Kind.FUTURE : Sequence.Kind.MONO, values));
                    return FlowValue.notNull("вычисляемая последовательность", call);
                }
            }
        }
        if (source != null
                && method.equals("switchIfEmpty")
                && arguments.size() == 1
                && (source.kind() == Sequence.Kind.MONO || source.kind() == Sequence.Kind.FLUX)) {
            Sequence alternative = sequenceOf(call.getArgument(0), state);
            if (alternative != null && alternative.kind() == source.kind()) {
                sequences.put(call, source.values().isEmpty() ? alternative : source);
                return FlowValue.notNull("резервная последовательность", call);
            }
        }
        if (name != null && arguments.size() == 1 && declaredTypes.containsKey(name)) {
            GeneratedMapping mapper = host.mapping(declaredTypes.get(name), method);
            if (mapper != null) {
                if (arguments.getFirst().isNull()) {
                    return FlowValue.nullValue("MapStruct получил null", call);
                }
                String actual = heapName(call.getArgument(0), state);
                if (actual != null && arguments.getFirst().isNotNull()) {
                    Map<String, FlowValue> mapped = new HashMap<>();
                    mapper.sources().forEach((to, from) -> {
                        int split = from.lastIndexOf('.');
                        String parent = split < 0 ? actual : actual + "." + from.substring(0, split);
                        FlowValue value = state.heap.property(parent, from.substring(split + 1));
                        if (value != null) {
                            mapped.put(to, value);
                        }
                    });
                    constructed.put(call, mapped);
                    return FlowValue.notNull("результат MapStruct", call);
                }
            }
        }
        if (!ownerType.isEmpty() && arguments.size() == 1) {
            FlowValue argument = arguments.getFirst();
            int check = FloatingValue.check(ownerType, method);
            if (check != 0 && argument.fp() != null) {
                FloatingValue fp = argument.fp();
                if (fp.refine(check, true) == null || fp.refine(check, false) == null) {
                    int flag = fp.refine(check, true) != null ? 1 : 0;
                    return FlowValue.number(flag, flag).withReason("известен класс числа с плавающей точкой", call);
                }
                return FlowValue.bool();
            }
            if ("sqrt".equals(method) && MATH_TYPES.contains(ownerType) && (argument.numeric() || argument.fp() != null)) {
                Double number = FloatingValue.convert(argument, false).exact();
                if (number != null) {
                    return floatingResult(call, FloatingValue.of(Math.sqrt(number), false), argument, argument);
                }
            }
        }
        if (name == null && (method.equals("builder") || builders.get(scope) != null)) {
            FlowValue built = builderCall(call, scope, method, arguments);
            if (built != null) {
                return built;
            }
        }
        if (name != null && method.startsWith("get") && method.length() > 3 && arguments.isEmpty()) {
            String field = Character.toLowerCase(method.charAt(3)) + method.substring(4);
            FlowValue property = state.heap.property(name, field);
            if (property != null) {
                return property;
            }
        }
        FlowValue textResult = SequenceOps.stringMethod(owner, source, method, arguments);
        if (textResult != null) {
            return textResult;
        }
        if ("get".equals(method) && arguments.size() == 1) {
            if (source != null && source.kind() == Sequence.Kind.LIST) {
                int size = source.values().size();
                if (!checkSymbolicIndex(call.getArgument(0), arguments.getFirst(), size, null, call, state)) {
                    checkIndex(arguments.getFirst(), size, call);
                }
            } else if (source == null && FlowEmptiness.emptyList(name, state, scope)) {
                checkIndex(arguments.getFirst(), 0, call);
            }
        }
        if (source != null && source.stream() && StreamReductions.terminal(call)
                && invalidSelection(source, call, state)) {
            return FlowValue.unknown();
        }
        if (source != null
                && source.optional()
                && source.values().isEmpty()
                && OPTIONAL_ACCESS.contains(method)
                && arguments.isEmpty()) {
            if (!OptionalFailures.handled(call)) {
                report(
                        FlowAnalysis.Kind.EMPTY_OPTIONAL,
                        call,
                        "Вызов '" + snippet(call) + "' обращается к пустому Optional");
            }
            return FlowValue.unknown();
        }
        if (source == null
                && name == null
                && arguments.size() == 1
                && (method.equals("of") || method.equals("just"))
                && !ownerType.endsWith("Optional")
                && !ownerType.endsWith("Mono")
                && (arguments.getFirst().length() != FlowValue.NO_LENGTH
                        || LocalTypes.typeOf(call.getArgument(0))
                                .filter(t -> t.endsWith("[]"))
                                .isPresent())) {
            return null;
        }
        SequenceOps.Result result = source == null && name == null && (scope.isNameExpr() || scope.isFieldAccessExpr())
                ? SequenceOps.factory(ownerType, method, arguments)
                : SequenceOps.call(source, call, arguments, (fn, element) -> applyMapper(fn, element, state));
        if (result == null) {
            return null;
        }
        if (result.sequence() != null) {
            rememberSequence(call, state, name, source, result.sequence());
        }
        if (result.scalar().numeric() && ("isEmpty".equals(method) || "isPresent".equals(method))) {
            return result.scalar().withReason("содержимое известно", call);
        }
        return result.scalar();
    }

    public void trackResource(MethodCallExpr call, FlowState state) {
        ResourceLifecycle.Closure closed = resources.observe(call, state, reporting && silent == 0);
        if (closed != null) {
            report(FlowAnalysis.Kind.USE_AFTER_CLOSE, call,
                    "Вызов '" + snippet(call) + "' использует уже закрытый ресурс. "
                            + "Выполните операцию до закрытия или откройте новый ресурс.",
                    Confidence.PROBABLE, closed.origin());
        }
    }

    public void escapeArguments(MethodCallExpr call, FlowState state) {
        for (Expression argument : call.getArguments()) {
            String ref = heapName(argument, state);
            if (ref != null) {
                state.heap.escape(ref);
            }
            if (argument instanceof LambdaExpr || argument instanceof MethodReferenceExpr) {
                for (String capture : FlowAccesses.namesIn(argument)) {
                    state.heap.escape(capture);
                }
            }
        }
        state.heap.invalidateEscaped().forEach(state::forgetObservations);
    }

    public FlowValue evaluateCall(MethodCallExpr call, FlowState state) {
        String method = call.getNameAsString();
        // if (context.tracer().getSpan() == null) return; context.tracer().getSpan().id(): значение цепочки уже
        // проверено, а ее повторное вычисление (вызов tracer()) само стерло бы этот факт
        String chain = state.hasFacts() && isRepeatableChain(call) ? expressionText.render(call) : null;
        FlowValue checkedEarlier = chain == null ? null : state.fact(chain);
        formulas.known.remove(call);
        callPredicates.remove(call);
        sequences.remove(call);
        arrays.forget(call);
        constructed.remove(call);
        builders.remove(call);
        FlowValue owner = null;
        Sequence source = null;
        String collection = null;
        if (call.getScope().isPresent()) {
            Expression scope = call.getScope().get();
            owner = evaluate(scope, state);
            source = sequenceOf(scope, state);
            dereference(scope, owner, call, state);
            if (source != null && (source.collection() || source.kind() == Sequence.Kind.MAP)
                    && !call.getArguments().isEmpty()) {
                collection = key(scope, state);
            }
        }
        FlowValue textLength = canReport() && StringIndexBounds.OPERATIONS.contains(method)
                ? StringIndexBounds.measure(call, owner, source, state) : null;
        // Получатель фиксируется до вычисления аргументов. Переприсваивание
        // ссылки в аргументе не переносит операцию на новый объект.
        boolean moved = collection != null && replacesReceiver(call, collection);
        if (moved) {
            state.forgetFactsOf(collection);
        }
        List<FlowValue> arguments = new ArrayList<>();
        for (Expression argument : call.getArguments()) {
            if (source != null
                    && source.kind() == Sequence.Kind.OPTIONAL
                    && source.values().isEmpty()
                    && argument instanceof LambdaExpr
                    && Set.of("map", "filter", "flatMap", "ifPresent").contains(method)) {
                arguments.add(FlowValue.notNull("лямбда", argument));
            } else if (source != null
                    && argument instanceof LambdaExpr lambda
                    && Set.of("forEach", "anyMatch", "allMatch", "noneMatch").contains(method)) {
                evaluateLambda(lambda, state, source);
                arguments.add(FlowValue.notNull("лямбда", lambda));
            } else {
                arguments.add(evaluate(argument, state));
            }
        }

        if (moved) {
            lastSummaries.remove(call);
            return FlowValue.unknown();
        }
        if (collection != null) {
            // Например, xs.add(xs.remove(0)) видит содержимое уже после remove.
            source = state.heap.sequence(collection);
        }
        Optional<FlowSummary> summary = host.summaryOf(call, state);
        boolean boundary = summary.isPresent() && host.asyncBoundary(call, state);
        FlowValue supplied = !boundary && method.equals("get") && arguments.isEmpty() && call.getScope().isPresent()
                ? host.supplierResult(call) : null;
        if (boundary) {
            summary = summary.map(FlowSummary::scheduled);
        }
        if (summary.isEmpty()) {
            if (exceptions != null && lambdaDepth == 0) {
                exceptions.add("", state);
            }
            if (canReport() && (source != null && source.queue() != null
                    || !arguments.isEmpty() && (arguments.getFirst().isNull() || method.equals("addAll")))) {
                Sequence input = method.equals("addAll") && arguments.size() == 1
                        ? sequenceOf(call.getArgument(0), state) : null;
                QueueOperations.Failure failure = QueueOperations.failure(call, source, arguments, input);
                if (failure != null && !CodeContexts.handlesRuntimeFailure(call, failure.exception())) {
                    report(failure.kind(), call, failure.reason() + ". Возникает " + failure.exception(),
                            Confidence.CONFIRMED);
                }
            }
            if (canReport() && !arguments.isEmpty()) {
                if (arguments.getLast().isNull() && VarargsFactory.rejectsArray(call, state, arrays)
                        && !CodeContexts.handlesRuntimeFailure(call, "NullPointerException")) {
                    report(FlowAnalysis.Kind.NULL_VARARGS_ARRAY, call.getArgument(arguments.size() - 1),
                            "Вызов " + method + "() получает null вместо массива varargs. "
                                    + "Возникнет NullPointerException. Передайте пустой массив или укажите тип "
                                    + "одного элемента, если метод допускает null",
                            Confidence.CONFIRMED, arguments.getLast().origin());
                }
                if (RandomDraw.generatorMethod(method)) {
                    String error = RandomRanges.invalid(call, arguments);
                    if (error != null && !CodeContexts.handlesRuntimeFailure(call, "IllegalArgumentException")) {
                        report(FlowAnalysis.Kind.INVALID_RANDOM_RANGE, call, error
                                + ". Вызов " + method + "() приведёт к IllegalArgumentException.", Confidence.CONFIRMED);
                    }
                }
                ArrayRanges.Failure failure = ArrayRanges.violation(call, arguments);
                if (failure != null && !failure.handled(call)) {
                    report(FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS, call, failure.message(call), Confidence.CONFIRMED);
                }
                Sequence input = method.equals("copyOf") ? sequenceOf(call.getArgument(0), state) : null;
                List<FlowValue> items = JdkSequences.immutableInputs(call, arguments, state, arrays);
                items = MapEntryContents.inputs(call, items, state, constructed);
                FlowNullInputs.Problem problem = FlowNullInputs.check(call, source, items, input);
                if (problem != null && !CodeContexts.isCaught(call, NULL_POINTER)) {
                    report(problem.kind(), problem.site(), problem.message(), problem.confidence(), problem.origin());
                }
            }
            FlowValue modeled = httpBodies.evaluate(call, arguments, state);
            if (modeled == null) {
                modeled = IntegralProjection.value(call, arguments, state);
            }
            if (modeled == null && bytecode != null) {
                modeled = bytecode.evaluate(call, arguments, formulas, primitiveTypes);
            }
            if (bytecode != null) {
                BytecodeContracts.Annotations meta = bytecode.annotations(call);
                for (int index : meta.nonNull()) {
                    if (index < arguments.size() && arguments.get(index).isNull()) {
                        report(
                                FlowAnalysis.Kind.NULL_ARGUMENT,
                                call.getArgument(index),
                                "Вызов " + method + "() передаёт null параметру с контрактом @NotNull или эквивалентным ограничением из JAR",
                                Confidence.PROBABLE,
                                arguments.get(index).origin());
                    }
                }
                for (int position : meta.checked()) {
                    NullAssertions.checkedArgument(call, position, arguments, state);
                }
                // Аннотация результата сама по себе не гарантирует неизменность переданных объектов.
                if (modeled == null && !meta.pure() && !arguments.isEmpty() && (meta.nullable() || meta.required())) {
                    escapeArguments(call, state);
                }
                if (modeled == null && supplied != null) {
                    modeled = supplied;
                }
                if (modeled == null && meta.nullable() && host.requiredDataSource(call)) {
                    modeled = FlowValue.notNull("Spring проверил источник данных при создании JdbcTemplate", call);
                }
                if (modeled == null && meta.nullable() && JdbcResultContracts.nonNull(call)) {
                    modeled = FlowValue.notNull("непустое значение JDBC при нормальном возврате", call);
                }
                if (modeled == null && meta.nullable() && JmixCallbackContracts.nonNullResult(call)) {
                    modeled = FlowValue.notNull("контракт обработчика Jmix", call);
                }
                if (modeled == null && meta.nullable()) {
                    modeled = FlowValue.maybeNull("контракт @Nullable из JAR", call);
                    if (state.hasFacts() && meta.read() != BytecodeContracts.Read.NONE && simpleReceiver(call)
                            && isRepeatableRead(call)) {
                        String expression = readExpression(call);
                        FlowValue prior = state.fact(expression);
                        if (checkedLibraryRead(prior, call, meta.read())) {
                            modeled = prior;
                        } else {
                            FlowValue copy = state.readCopy(expression);
                            if (copy != null && copy.isNotNull() && (copy.origin() instanceof BinaryExpr
                                    || copy.origin() instanceof InstanceOfExpr)) {
                                modeled = copy;
                            }
                        }
                    }
                }
                if (modeled == null && meta.required()) {
                    modeled = FlowValue.notNull("контракт ненулевого результата из JAR", call);
                }
                // Аннотация результата не доказывает, что сам получатель остался неизменным.
                if (modeled != null && state.hasFacts() && !meta.pure()
                        && meta.read() == BytecodeContracts.Read.NONE && !FlowLibrary.isQuery(method)) {
                    Expression scope = call.getScope().map(this::unwrap).orElse(null);
                    if (scope == null || scope.isThisExpr() || scope.isSuperExpr()) {
                        state.forgetObservations("this");
                    } else {
                        String receiver = key(scope, state);
                        if (receiver != null) {
                            state.forgetObservations(receiver, true);
                        }
                    }
                }
            }
            if (modeled == null) {
                modeled = modeledCall(call, state, owner, source, arguments);
            }
            if (modeled != null) {
                lastSummaries.remove(call);
                trackResource(call, state);
                return modeled;
            }
        }
        if (boundary || summary.isEmpty() && !FlowLibrary.isQuery(method)) {
            escapeArguments(call, state);
        }
        // Общие сводки и проверки гипотез о null не зависят от текущего стека уточнений.
        Optional<FlowAnalysis.Specialization> specific = reporting && !boundary
                ? summary.flatMap(base -> host.specialize(
                        call, base, arguments, state, expr -> symbolic() ? formulas.read(expr, primitiveTypes) : null))
                : Optional.empty();
        boolean conditionalExit = false;
        if (specific.isPresent()) {
            conditionalExit = specific.get().summary().neverReturns()
                    && !summary.orElseThrow().neverReturns();
            summary = Optional.of(specific.get().summary());
            for (FlowAnalysis.Finding error : specific.get().errors()) {
                reportCallError(call, error);
            }
        }
        if (lambdaDepth == 0 && summary.isPresent()) {
            propagateExceptions(call, summary.get(), arguments, state);
        }
        FlowValue result = summary.isPresent()
                ? applySummary(call, summary.get(), arguments, state, specific.isPresent())
                : libraryCall(call, method, arguments, state, textLength);
        if (supplied != null && !result.isNull()) {
            result = supplied;
        }
        if (conditionalExit) {
            exitDependsOnArguments = true;
            deathReason = "метод '" + method + "' с этими аргументами не возвращает управление";
        }

        // Метод своего объекта мог изменить поля - если только по его сводке не видно обратное
        boolean isOwn = call.getScope()
                .map(scope -> scope.isThisExpr() || scope.isSuperExpr())
                .orElse(true);
        boolean passesThis = call.getArguments().stream().map(this::unwrap).anyMatch(Expression::isThisExpr);
        boolean keepsFields = summary.isPresent() && !summary.get().mutatesFields();
        // Сводка описывает поля получателя. Объект, переданный параметром, тоже могли изменить.
        if (passesThis || isOwn && !keepsFields) {
            flushFields(state);
            if (!passesThis && summary.isPresent() && summary.get().contract() != null) {
                restoreReceiver(null, summary.get().contract().receiverWrites(), arguments, state);
            }
            mutatesFields = true;
        }
        checkOptionalAccess(call, state);
        summary.map(FlowSummary::contract).map(MethodContract::sequence).ifPresent(seq -> sequences.put(call, seq));
        if (summary.isPresent()) {
            lastSummaries.put(call, summary.get());
        } else {
            lastSummaries.remove(call);
        }
        trackObjectState(call, arguments, state, summary.orElse(null));
        trackResource(call, state);
        if (symbolic() && summary.isPresent() && summary.get().contract() != null) {
            SymbolicSummary applied =
                    summary.get().contract().symbolic().instantiate(call, formulas, primitiveTypes, state);
            if (applied.value() != null) {
                formulas.known.put(call, applied.value());
            }
            if (applied.predicate() != null) {
                callPredicates.put(call, applied.predicate());
            }
        }
        // Результат вызова с записью в получатель или аргумент нельзя брать из прошлой проверки.
        if (summary.filter(FlowSummary::changesObjects).isPresent()
                || checkedEarlier != null && !isRepeatableRead(call)) {
            return result;
        }
        if (checkedEarlier != null && state.fact(chain) == null) {
            state.learn(chain, checkedEarlier, FlowAccesses.namesIn(call));
        }
        return known(call, result, state);
    }

    public boolean replacesReceiver(MethodCallExpr call, String name) {
        for (Expression argument : call.getArguments()) {
            if (!argument.isNameExpr() && !argument.isLiteralExpr() && accesses.assignedIn(argument).contains(name)) {
                return true;
            }
        }
        return false;
    }

    // Цепочка вызовов без аргументов от переменной либо this, которая при повторе дает то же значение
    private boolean isRepeatableChain(MethodCallExpr call) {
        Expression current = call;
        int calls = 0;
        while (current instanceof MethodCallExpr link) {
            if (!link.getArguments().isEmpty()
                    || ADVANCING_CALL.matcher(link.getNameAsString()).matches()
                    || link.getScope().isEmpty()) {
                return false;
            }
            calls++;
            current = unwrap(link.getScope().get());
        }
        return calls > 1 && (current.isNameExpr() || current.isThisExpr() || current.isFieldAccessExpr());
    }

    // optional.get() там, где известно, что значения нет
    private void checkOptionalAccess(MethodCallExpr call, FlowState state) {
        Optional<String> receiver = receiverOf(call);
        if (receiver.isEmpty() || !call.getArguments().isEmpty() || !OPTIONAL_ACCESS.contains(call.getNameAsString())) {
            return;
        }
        FlowValue present = state.fact(receiver.get() + IS_PRESENT_CALL);
        if (present != null && present.isConstant(0) && !OptionalFailures.handled(call)) {
            report(
                    FlowAnalysis.Kind.EMPTY_OPTIONAL,
                    call,
                    "'" + receiver.get() + "' здесь всегда пуст (" + describeFact(present) + "): вызов '"
                            + snippet(call) + "' завершится NoSuchElementException; похоже, перепутаны ветки условия");
        }
    }

    /**
     * Запоминает, что стало известно об объекте после вызова его метода, и забывает то, что вызов мог изменить:
     * после list.add(x) список не пуст, после user.setName(null) геттер вернет null, а после неизвестного
     * метода о состоянии объекта не известно ничего
     */
    private void trackObjectState(
            MethodCallExpr call, List<FlowValue> arguments, FlowState state, FlowSummary summary) {
        MethodContract contract = summary == null ? null : summary.contract();
        for (int i = 0; i < call.getArguments().size(); i++) {
            Expression expression = unwrap(call.getArgument(i));
            String name = heapName(expression, state);
            if (name == null || arguments.get(i).numeric()) {
                continue;
            }
            if (contract != null && !contract.writes().containsKey(i)) {
                continue;
            }
            if (contract == null || changedLater(call, i, state)) {
                state.forgetFactsOf(name);
                continue;
            }
            Map<String, FlowValue> updates = contract.writes().get(i);
            state.forgetFactsOf(name, updates.keySet());
            if (contract.closedParameters().contains(i)) {
                state.heap.closeResource(name, declaredTypes.get(name), call);
            }
            for (Entry<String, FlowValue> write : updates.entrySet()) {
                if (SIZE_CALL.equals(write.getKey())) {
                    for (String alias : state.heap.aliases(name, true)) {
                        learnSize(
                                alias, write.getValue().withReason("размер после вызова", call), Set.of(alias), state);
                    }
                }
                FlowValue written = write.getValue();
                if (written.param() >= 0 && written.param() < arguments.size()) {
                    written = arguments.get(written.param());
                }
                state.heap.write(name, write.getKey(), written);
            }
        }
        String method = call.getNameAsString();
        if (call.getScope().isEmpty() || contract == null && FlowLibrary.isQuery(method)
                || summary != null && !summary.mutatesFields()) {
            return;
        }
        Expression scope = unwrap(call.getScope().get());
        if (!(scope.isNameExpr() || scope.isFieldAccessExpr() || scope.isMethodCallExpr() && contract != null)) {
            return;
        }
        String object = heapName(scope, state);
        if (object == null) {
            if (scope.isMethodCallExpr()) {
                return;
            }
            object = scope.toString();
        }
        Sequence previous = state.heap.sequence(object);
        state.forgetFactsOf(object, contract == null ? Set.of() : contract.receiverWrites().keySet());
        if (contract != null) {
            restoreReceiver(object, contract.receiverWrites(), arguments, state);
            return;
        }
        if (FlowLibrary.adds(method) && !arguments.isEmpty()) {
            if (previous != null
                    && previous.kind() == Sequence.Kind.LIST
                    && "add".equals(method)
                    && arguments.size() == 1
                    && previous.values().size() < Sequence.LIMIT) {
                List<FlowValue> elements = new ArrayList<>(previous.values());
                elements.add(arguments.getFirst());
                state.heap.replaceSequence(object, previous.replacing(elements));
            }
            for (String alias : state.heap.aliases(object, true)) {
                learnSize(
                        alias,
                        FlowValue.number(1, FlowValue.MAX).withReason("в коллекцию добавлен элемент", call),
                        Set.of(alias),
                        state);
            }
        } else if (CLEAR.equals(method) && arguments.isEmpty()) {
            if (previous != null && previous.collection()) {
                state.heap.replaceSequence(object, previous.replacing(List.of()));
            }
            state.heap.write(object, SIZE_CALL, FlowValue.number(0, 0));
            for (String alias : state.heap.aliases(object, true)) {
                learnSize(alias, FlowValue.number(0, 0).withReason("коллекция очищена", call), Set.of(alias), state);
            }
        } else if (arguments.size() == 1
                && method.startsWith(SETTER_PREFIX)
                && method.length() > SETTER_PREFIX.length()) {
            // user.setName(value): user.getName() вернет то же значение
            FlowValue written = arguments.get(0);
            String property = method.substring(SETTER_PREFIX.length());
            if (written.isNull() || written.isNotNull() || written.isNullish()) {
                state.learn(scope + ".get" + property + "()", written, FlowAccesses.namesIn(scope));
                state.heap.write(object, Character.toLowerCase(property.charAt(0)) + property.substring(1), written);
            }
        }
    }

    private boolean changedLater(MethodCallExpr call, int index, FlowState state) {
        for (int i = index + 1; i < call.getArguments().size(); i++) {
            if (mayChange(call.getArgument(index), call.getArgument(i), state)) {
                return true;
            }
        }
        return false;
    }

    private boolean stableLibraryRead(MethodCallExpr call) {
        return bytecode != null && call.getArguments().isEmpty() && simpleReceiver(call)
                && bytecode.annotations(call).read() != BytecodeContracts.Read.NONE && isRepeatableRead(call);
    }

    // Унаследованный getX() читает тот же объект, что и this.getX(). Общий префикс снимает
    // проверку после вызова, который мог поменять поля этого объекта.
    private String readExpression(Expression expression) {
        if (expression instanceof MethodCallExpr call
                && (call.getScope().isEmpty() || call.getScope().orElseThrow().isEnclosedExpr())
                && stableLibraryRead(call)) {
            String receiver = call.getScope().map(this::unwrap).map(expressionText::render).orElse("this");
            return receiver + "." + call.getNameAsString() + "()";
        }
        return expressionText.render(expression);
    }

    // У абстрактного геттера нет тела. Предыдущее обращение само по себе контракт не усиливает.
    private boolean checkedLibraryRead(FlowValue prior, MethodCallExpr call, BytecodeContracts.Read read) {
        return prior != null && prior.isNotNull()
                && (read == BytecodeContracts.Read.FIELD || prior.origin() instanceof BinaryExpr
                || prior.origin() instanceof InstanceOfExpr
                || prior.origin() instanceof MethodCallExpr guard
                && guard.getArguments().stream().map(Nodes::unwrap).anyMatch(call::equals));
    }

    private String describeFact(FlowValue fact) {
        int line = fact.line();
        return (fact.reason().isEmpty() ? "это следует из проверки выше" : fact.reason())
                + (line > 0 ? " на строке " + line : "");
    }

    // То же выражение уже проверено на null либо к нему уже обращались: user.getName() после
    // if (user.getName() != null). Считаем, что между проверкой и использованием значение не менялось
    public FlowValue known(Expression expression, FlowValue value, FlowState state) {
        // О значении, которое и так точно не null, факт ничего не добавит; для числа факт уточняет диапазон
        if (!state.hasFacts() || value.isNotNull() && !value.numeric()) {
            return value;
        }
        FlowValue fact = state.fact(expressionText.render(expression));
        return fact == null ? value : fact;
    }

    private void reportCallError(MethodCallExpr call, FlowAnalysis.Finding error) {
        if (silent != 0 || context != null && lambdaDepth > 0) {
            return;
        }
        if (error.kind() == FlowAnalysis.Kind.EMPTY_OPTIONAL && OptionalFailures.handled(call)) {
            return;
        }
        if (error.kind() == FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS
                && StringIndexBounds.causedByText(error) && StringIndexBounds.caught(call)) {
            return;
        }
        List<String> chain = new ArrayList<>();
        FlowAnalysis.Finding cause = error;
        while (true) {
            Node site = cause.node();
            String owner = site.findAncestor(TypeDeclaration.class)
                    .map(type -> type.getNameAsString() + ".")
                    .orElse("");
            String method = site.findAncestor(MethodDeclaration.class)
                    .map(MethodDeclaration::getNameAsString)
                    .orElse(call.getNameAsString());
            chain.add(owner + method + " (строка " + lineOf(site) + ")");
            if (cause.cause() == null) {
                break;
            }
            cause = cause.cause();
        }
        String message = cause.message() + (cause.message().endsWith(".") ? " " : ". ") + "Путь вызова "
                + String.join(" → ", chain);
        findings.add(new FlowAnalysis.Finding(error.kind(), call, message, error.confidence(), error));
    }

    private boolean suppliedNullish(FlowValue value) {
        if (context == null || value.param() < 0 || !value.isNullish()) {
            return false;
        }
        FlowValue input = context.parameters().get(value.param());
        return input != null && input.nullness() == value.nullness();
    }

    private void restoreReceiver(
            String owner, Map<String, FlowValue> writes, List<FlowValue> arguments, FlowState state) {
        writes.forEach((field, value) -> {
            FlowValue written =
                    value.param() >= 0 && value.param() < arguments.size() ? arguments.get(value.param()) : value;
            if (owner != null) {
                state.heap.write(owner, field, written);
            } else if (fields.names().contains(THIS + field)) {
                state.assign(THIS + field, written);
            }
        });
    }

    // Состояние до нормального возврата. Условия успешного вызова здесь ещё не действуют.
    private void propagateExceptions(
            MethodCallExpr call, FlowSummary summary, List<FlowValue> arguments, FlowState state) {
        MethodContract contract = summary.contract();
        if (contract == null || contract.exceptions().isEmpty()) {
            if (exceptions != null) {
                exceptions.add("", state);
            }
            return;
        }
        for (MethodContract.ExceptionalExit exit : contract.exceptions()) {
            FlowState thrown = state.copy();
            boolean feasible = true;
            for (Entry<Integer, IntegralRange> bound : exit.bounds().entrySet()) {
                int i = bound.getKey();
                String key = key(call.getArgument(i), state);
                FlowValue input = arguments.get(i);
                if (key == null
                        || !input.numeric()
                        || state.get(key) != input
                        || input.range().wide() != bound.getValue().wide()) {
                    continue;
                }
                IntegralRange range = thrown.get(key).range().intersect(bound.getValue());
                if (range == null) {
                    feasible = false;
                    break;
                }
                thrown.refine(key, input.withRange(range));
            }
            if (!feasible) {
                continue;
            }
            exit.writes().forEach((index, changes) -> {
                String object = heapName(call.getArgument(index), state);
                if (object == null) {
                    return;
                }
                thrown.forgetFactsOf(object);
                if (!changedLater(call, index, state)) {
                    changes.forEach((field, value) -> thrown.heap.write(
                            object, field, value.param() >= 0 ? arguments.get(value.param()) : value));
                }
            });
            if (summary.mutatesFields()) {
                Expression scope = call.getScope().orElse(null);
                if (scope == null || scope.isThisExpr() || scope.isSuperExpr()) {
                    flushFields(thrown);
                    restoreReceiver(null, exit.receiver(), arguments, thrown);
                } else {
                    String receiver = heapName(scope, state);
                    if (receiver != null) {
                        thrown.forgetFactsOf(receiver);
                        restoreReceiver(receiver, exit.receiver(), arguments, thrown);
                    }
                }
            }
            (exceptions == null ? escaping : exceptions).add(exit.type(), thrown);
        }
    }

    /** Для переопределяемого метода даже единственное видимое тело не гарантирует выбор во время исполнения. */
    public static boolean exactBody(MethodDeclaration method) {
        if (method == null) {
            return false;
        }
        Node owner = method.getParentNode().orElse(null);
        return method.isPrivate() || method.isStatic() || method.isFinal()
                || owner instanceof ClassOrInterfaceDeclaration type && type.isFinal()
                || owner instanceof TypeDeclaration<?> declaration && declaration.isRecordDeclaration();
    }

    private FlowValue applySummary(
            MethodCallExpr call, FlowSummary summary, List<FlowValue> arguments, FlowState state, boolean specialized) {
        String method = call.getNameAsString();
        // Set.copyOf не сохраняет порядок. Диагностики одного вызова выдаём слева направо.
        Set<Integer> dereferenced = summary.dereferencedParams();
        int candidates = dereferenced.isEmpty() ? 0 : Math.min(arguments.size(), call.getArguments().size());
        for (int index = 0; index < candidates; index++) {
            if (!dereferenced.contains(index)) {
                continue;
            }
            FlowValue argument = arguments.get(index);
            Expression expression = call.getArgument(index);
            MethodDeclaration declaration = argument.isNullish() ? host.accessorTarget(call) : null;
            if (declaration != null && GuardedLockArguments.safe(call, index, declaration)) {
                continue;
            }
            if (suppliedNullish(argument)) {
                if (silent == 0 && lambdaDepth == 0) {
                    dereferencedParams.add(argument.param());
                }
            } else if (argument.isNull()
                    && specialized
                    && !summary.nonNullAfterCall().contains(index)) {
                report(
                        FlowAnalysis.Kind.NULL_ARGUMENT,
                        expression,
                        "В метод '" + method + "' передаётся null. В одной из веток метод обращается к этому параметру"
                                + argumentLabel(index, declaration),
                        Confidence.PROBABLE);
            } else if (argument.isNull()) {
                // И null, и обращение к нему видны прямо в коде
                report(
                        FlowAnalysis.Kind.NULL_ARGUMENT,
                        expression,
                        "В метод '" + method + "' передается null (" + describe(expression, argument) + "), а метод"
                                + " обращается к этому параметру без проверки. Возможен NullPointerException"
                                + argumentLabel(index, declaration),
                        Confidence.CONFIRMED);
            } else if (argument.isNullish() && !isAssertedAway(argument)) {
                report(
                        FlowAnalysis.Kind.NULL_ARGUMENT,
                        expression,
                        "В метод '" + method + "' передается значение, которое может быть null ("
                                + describe(expression, argument) + "). Метод обращается к параметру без проверки"
                                + argumentLabel(index, declaration));
            } else if (argument.nullness() == FlowValue.Nullness.UNKNOWN
                    && argument.param() >= 0
                    && conditionDepth == 0
                    && !exitedEarly) {
                // Параметр уходит дальше в метод, который к нему обращается: обращение считается и нашим
                dereferencedParams.add(argument.param());
            }
        }
        for (int index : summary.nonNullAfterCall()) {
            Expression expression = call.getArgument(index);
            String variable = key(expression, state);
            if (variable != null
                    && state.get(variable) == arguments.get(index)
                    && !arguments.get(index).isNotNull()) {
                state.refine(
                        variable,
                        state.get(variable)
                                .withNullness(
                                        FlowValue.Nullness.NOT_NULL,
                                        "метод '" + method + "' не вернул бы управление, будь значение null",
                                        call));
            }
        }
        for (Entry<Integer, IntegralRange> bound : summary.boundsAfterCall().entrySet()) {
            int index = bound.getKey();
            String variable = key(call.getArgument(index), state);
            FlowValue original = arguments.get(index);
            if (variable == null || !original.numeric() || state.get(variable) != original) {
                continue;
            }
            IntegralRange range = original.range().intersect(bound.getValue());
            if (range != null) {
                state.refine(variable, original.withRange(range));
            }
        }
        if (!summary.boundsAfterCall().isEmpty()) {
            state.propagateBounds();
        }
        if (summary.neverReturns()) {
            terminate("метод '" + method + "' на строке " + lineOf(call)
                    + " не возвращает управление: он всегда бросает исключение");
        }

        FlowValue returned = summary.returned();
        if (returned.fp() != null) {
            return FlowValue.floating(returned.fp());
        }
        if (returned.isNull() && (specialized || exactBody(host.accessorTarget(call)))) {
            String condition = specialized ? " с этими аргументами" : "";
            return FlowValue.nullValue("метод '" + method + "'" + condition + " возвращает null", call);
        }
        if (returned.isNullish() && !returned.isNull() && NullableResultGuards.excludesNull(call, host)) {
            return FlowValue.unknown();
        }
        // getString(KEY, DEFAULT_VALUE): метод возвращает null, только если null передали в запасное значение
        boolean defaultGiven = summary.nonNullIfArgument().stream()
                .anyMatch(index ->
                        index < arguments.size() && arguments.get(index).isNotNull());
        if (returned.isNullish() && defaultGiven) {
            return FlowValue.unknown();
        }
        if (returned.isNullish()) {
            if (!arguments.isEmpty() && JdbcCallbackContracts.nonNull(call, host.accessorTarget(call))) {
                return FlowValue.notNull("ResultSetExtractor возвращает значение", call);
            }
            if (returned.origin() instanceof MethodDeclaration) {
                return FlowValue.maybeNull("метод '" + method + "' помечен @Nullable", call);
            }
            // Частота проверок в других местах не исключает null на данном пути.
            int line = returned.line();
            return FlowValue.maybeNull(
                    "метод '" + method + "' может вернуть null"
                            + (line > 0 ? " (строка " + line + " в его файле)" : ""),
                    call);
        }
        if (returned.numeric()) {
            return FlowValue.number(returned.range());
        }
        if (returned.isNotNull() && returned.origin() instanceof StringLiteralExpr literal) {
            return FlowValue.notNull("метод возвращает фиксированную строку", literal);
        }
        if (returned.isNotNull() && returned.length() != FlowValue.NO_LENGTH) {
            return FlowValue.array(returned.length(), call);
        }
        return returned.isNotNull()
                ? FlowValue.notNull("метод '" + method + "' не возвращает null", call)
                : FlowValue.unknown();
    }

    public FlowValue libraryCall(MethodCallExpr call, String method, List<FlowValue> arguments, FlowState state) {
        return libraryCall(call, method, arguments, state, null);
    }

    public FlowValue libraryCall(MethodCallExpr call, String method, List<FlowValue> arguments,
                                 FlowState state, FlowValue textLength) {
        FlowLibraryCalls.Result result = FlowLibraryCalls.evaluate(call, method, arguments, state, expressionText);
        if (result.action() == FlowLibraryCalls.Action.NEVER_RETURNS) {
            terminate("вызов '" + method + "' на строке " + lineOf(call) + " не возвращает управление");
        } else if (result.action() == FlowLibraryCalls.Action.THROWS) {
            terminated = true;
            deathReason = "";
        } else if (result.action() == FlowLibraryCalls.Action.CHECK_INDEX && canReport()
                && (textLength != null || StringIndexBounds.supported(call)) && !StringIndexBounds.caught(call)) {
            String invalid = StringIndexBounds.invalid(method, arguments, textLength);
            if (invalid != null) {
                report(FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS, call, invalid, Confidence.CONFIRMED);
            } else if (symbolic()
                    && arguments.size() <= 2
                    && LocalTypes.typeOf(call.getScope().get())
                            .filter("String"::equals)
                            .isPresent()
                    && smt.violation(currentMethod, call, false) == Verdict.ALWAYS) {
                report(
                        FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS,
                        call,
                        "Для всех строк на этом пути границы " + method + " некорректны",
                        Confidence.CONFIRMED);
            } else {
                arguments.forEach(argument -> checkIndex(argument, FlowValue.NO_LENGTH, call));
            }
        }
        return result.value();
    }

    private void terminate(String reason) {
        terminated = true;
        deathReason = reason;
    }

    private static String argumentLabel(int index, MethodDeclaration declaration) {
        String label = " (аргумент №" + (index + 1);
        if (declaration == null || index >= declaration.getParameters().size()) {
            return label + ")";
        }
        return label + ", '" + declaration.getParameter(index).getNameAsString() + "')";
    }

    // Утверждение после чтения внешних данных само по себе не защищает от неверного ввода без -ea.
    private boolean isAssertedAway(FlowValue value) {
        Node origin = value.origin();
        if (origin == null
                || origin.findAncestor(AssertStmt.class).isEmpty()
                || !(origin instanceof BinaryExpr check)) {
            return false;
        }
        Expression checked = unwrap(check.getLeft()).isNullLiteralExpr() ? check.getRight() : check.getLeft();
        return LocalTypes.findInitializer(unwrap(checked))
                .map(this::unwrap)
                .filter(initializer -> initializer instanceof MethodCallExpr call
                        && INPUT_PARSING.matcher(call.getNameAsString()).matches())
                .isEmpty();
    }

    /**
     * @param target выражение, к значению которого обращаются, например user в user.getName()
     * @param place  само обращение, на которое указывает находка
     */
    private void dereference(Expression target, FlowValue value, Node place, FlowState state) {
        Expression unwrapped = unwrap(target);
        String symbol = key(unwrapped, state);
        if (symbol != null && place instanceof MethodCallExpr call) {
            MethodDeclaration declaration = state.accessorTarget(call);
            if (declaration != null && declaration.isStatic()) {
                return;
            }
        }
        if (symbolic() && symbol != null && !value.isNotNull() && !value.isNull() && state.smt.tracksNullness(symbol)) {
            Proof nullness = checkFailure(state, SmtFormula.nullCheck(symbol, true), place);
            if (nullness.verdict() == Verdict.ALWAYS) {
                value = value.withNullness(
                        FlowValue.Nullness.NULL, "следует из условий пути. " + nullness.explanation(), null);
            }
            if (nullness.verdict() == Verdict.NEVER) {
                value = value.withNullness(FlowValue.Nullness.NOT_NULL, "следует из условий пути", null);
            }
        }
        if (suppliedNullish(value)) {
            // Находка относится к фактическому аргументу. Через обёртки переносим номер параметра.
            if (silent == 0 && lambdaDepth == 0) {
                dereferencedParams.add(value.param());
            }
        } else if (value.isNull()) {
            // Проверка и обращение в одном условии (x == null && x.isEmpty()) - предмет отдельного правила
            if (!isInSameCondition(value.origin(), place)) {
                report(
                        FlowAnalysis.Kind.NULL_DEREFERENCE,
                        place,
                        "'" + snippet(unwrapped) + "' здесь всегда null (" + describe(unwrapped, value)
                                + "): обращение '" + snippet(place) + "' завершится NullPointerException",
                        null,
                        value.origin());
            }
        } else if (value.nullness() == FlowValue.Nullness.MAYBE_NULL
                && !isAssertedAway(value)
                && place.findAncestor(AssertStmt.class).isEmpty()
                && !CodeContexts.isCaught(place, NULL_POINTER)) {
            if (VolatileRead.repeated(value) && VolatileWrites.protectedRead(unwrapped, value.origin(), state)) {
                return;
            }
            if (VolatileRead.repeated(value)) {
                report(FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE, place,
                        "'" + snippet(unwrapped) + "' может быть null (" + describe(unwrapped, value) + ")."
                                + " Сохраните результат первого чтения в локальной переменной и проверяйте её перед использованием.",
                        VolatileRead.confidence(value), value.origin());
            } else {
                report(
                        FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE,
                        place,
                        "'" + snippet(unwrapped) + "' может быть null (" + describe(unwrapped, value) + "), а обращение '"
                                + snippet(place)
                                + "' идет без проверки; добавьте проверку либо обработайте отсутствие значения",
                        null,
                        value.origin());
            }
        } else if (value.nullness() == FlowValue.Nullness.UNKNOWN
                && value.param() >= 0
                && conditionDepth == 0
                && !exitedEarly) {
            dereferencedParams.add(value.param());
        }

        // После обращения значение не null: иначе выполнение сюда бы не дошло. Заодно это убирает повторы
        String variable = key(unwrapped, state);
        if (variable != null) {
            if (!value.isNotNull()) {
                boolean local = unwrapped instanceof NameExpr name && variable.equals(name.getNameAsString());
                FlowValue refined = local && value.nullness() == FlowValue.Nullness.UNKNOWN
                        ? value.afterDereference(place)
                        : value.withNullness(FlowValue.Nullness.NOT_NULL, "к значению уже обращались", place);
                state.refine(variable, refined);
            }
        } else if (value.isNullish() && (unwrapped instanceof MethodCallExpr || unwrapped instanceof FieldAccessExpr)
                && isRepeatableRead(unwrapped)) {
            state.learn(
                    unwrapped.toString(),
                    value.withNullness(FlowValue.Nullness.NOT_NULL, "к значению уже обращались", place),
                    FlowAccesses.namesIn(unwrapped));
        }
    }

    private boolean isInSameCondition(Node origin, Node place) {
        if (origin instanceof MethodCallExpr || origin instanceof MethodReferenceExpr) {
            return false;
        }
        Node root = origin;
        while (root != null && root.getParentNode().orElse(null) instanceof Expression parent) {
            root = parent;
        }
        return root != null && Nodes.isInside(place, root);
    }

    private String describe(Expression expression, FlowValue value) {
        int line = value.line();
        String where = line > 0 && !(value.origin() instanceof MethodCallExpr && value.origin() == expression)
                ? " на строке " + line
                : "";
        return value.reason().isEmpty() ? "причина неизвестна" : value.reason() + where;
    }

    // --------------------------------------------------------------------------------------------- условия

    /**
     * Разбирает условие: возвращает состояния для случаев "истинно" и "ложно", уточненные самим условием.
     * Если один из исходов невозможен, условие всегда истинно либо всегда ложно - об этом сообщается
     */
    public Branches branch(Expression rawCondition, FlowState state) {
        Expression condition = unwrap(rawCondition);
        Branches branches = split(condition, state);
        refineBranch(branches.whenTrue(), condition, true);
        refineBranch(branches.whenFalse(), condition, false);
        return branches;
    }

    public void refineBranch(FlowState state, Expression condition, boolean truth) {
        if (state == null) {
            return;
        }
        httpBodies.refine(condition, truth, state);
        if (state.hasCorrelations()) {
            state.applyCondition(expressionText.render(condition), truth);
        }
        state.selectAlternatives();
    }

    private Branches split(Expression condition, FlowState state) {
        if (condition instanceof BooleanLiteralExpr literal) {
            return literal.getValue() ? new Branches(state, null) : new Branches(null, state);
        }
        if (condition instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return branch(unary.getExpression(), state).swapped();
        }
        if (condition instanceof BinaryExpr binary) {
            return splitBinary(binary, state);
        }
        if (condition instanceof InstanceOfExpr instanceOf) {
            return splitInstanceOf(instanceOf, state);
        }
        if (condition instanceof MethodCallExpr call) {
            return splitCall(call, state);
        }
        if ((condition instanceof NameExpr || condition instanceof FieldAccessExpr) && key(condition, state) != null) {
            return splitFlag(key(condition, state), condition, state);
        }
        FlowValue value = evaluate(condition, state);
        if (value.isConstant(1)) {
            return new Branches(state, null);
        }
        return value.isConstant(0) ? new Branches(null, state) : new Branches(state.copy(), state);
    }

    // Для обычных вызовов сравнение с true/false проверяет и константы из сводок метода.
    private boolean presencePredicate(Expression expression) {
        return expression instanceof MethodCallExpr call
                && (EmptyPredicates.resolve(call) != EmptyPredicates.UNKNOWN
                || call.getArguments().isEmpty() && call.getScope().isPresent()
                && (IS_PRESENT.equals(call.getNameAsString()) || IS_EMPTY.equals(call.getNameAsString())
                        || call.getNameAsString().equals("hasBody")));
    }

    private Branches splitBinary(BinaryExpr binary, FlowState state) {
        switch (binary.getOperator()) {
            case AND: {
                Branches left = branch(binary.getLeft(), state);
                if (left.whenTrue() == null) {
                    return left;
                }
                conditionDepth++;
                Branches right = branch(binary.getRight(), left.whenTrue());
                conditionDepth--;
                FlowState whenFalse = BranchCorrelations.shortCircuit(
                        binary.getRight(), true, left.whenFalse(), right.whenFalse());
                return new Branches(right.whenTrue(), whenFalse);
            }
            case OR: {
                Branches left = branch(binary.getLeft(), state);
                if (left.whenFalse() == null) {
                    return left;
                }
                conditionDepth++;
                Branches right = branch(binary.getRight(), left.whenFalse());
                conditionDepth--;
                FlowState whenTrue = BranchCorrelations.shortCircuit(
                        binary.getRight(), false, left.whenTrue(), right.whenTrue());
                return new Branches(whenTrue, right.whenFalse());
            }
            case EQUALS:
            case NOT_EQUALS: {
                boolean isEquals = binary.getOperator() == BinaryExpr.Operator.EQUALS;
                Expression left = unwrap(binary.getLeft());
                Expression right = unwrap(binary.getRight());
                if (left.isNullLiteralExpr() || right.isNullLiteralExpr()) {
                    Branches branches = splitNullCheck(binary, left.isNullLiteralExpr() ? right : left, state);
                    return isEquals ? branches : branches.swapped();
                }
                if (right instanceof BooleanLiteralExpr expected && presencePredicate(left)) {
                    Branches branches = branch(left, state);
                    return isEquals == expected.getValue() ? branches : branches.swapped();
                }
                if (left instanceof BooleanLiteralExpr expected && presencePredicate(right)) {
                    Branches branches = branch(right, state);
                    return isEquals == expected.getValue() ? branches : branches.swapped();
                }
                return splitComparison(binary, state);
            }
            case LESS:
            case LESS_EQUALS:
            case GREATER:
            case GREATER_EQUALS:
                return splitComparison(binary, state);
            default: {
                evaluate(binary, state);
                return new Branches(state.copy(), state);
            }
        }
    }

    /**
     * @return состояния для "значение равно null" и "значение не равно null"
     */
    private Branches splitNullCheck(BinaryExpr check, Expression checked, FlowState state) {
        FlowValue value = evaluate(checked, state);
        if (value.isNull()) {
            reportConstant(
                    check,
                    check.getOperator() == BinaryExpr.Operator.EQUALS,
                    "'" + snippet(checked) + "' здесь всегда null: " + describe(checked, value));
            return new Branches(state, null);
        }
        if (value.isNotNull()) {
            boolean trueForNonNull = check.getOperator() != BinaryExpr.Operator.EQUALS;
            if (!reportLateNullCheck(check, checked, value, trueForNonNull)) {
                reportConstant(check, trueForNonNull,
                        "'" + snippet(checked) + "' здесь не может быть null: " + describe(checked, value));
            }
            return new Branches(null, state);
        }
        String variable = key(subject(checked), state);
        if (variable == null) {
            FlowState whenNull = state.copy();
            if (VolatileRead.checked(checked, readExpression(checked), check, state)) {
                return new Branches(whenNull, state);
            }
            boolean isRead = checked instanceof MethodCallExpr || checked instanceof FieldAccessExpr;
            if (isRead && isRepeatableRead(checked)) {
                state.learn(
                        readExpression(checked),
                        value.withNullness(FlowValue.Nullness.NOT_NULL, "значение уже проверено на null", check),
                        FlowAccesses.namesIn(checked));
            }
            return new Branches(whenNull, state);
        }
        Fact nullTest = symbolic() ? SmtFormula.nullCheck(variable, true) : null;
        Proof nullness =
                nullTest != null && state.smt.tracksNullness(variable) ? prove(state, nullTest) : Proof.UNKNOWN;
        FlowState whenNull = state.copy();
        if (nullTest != null) {
            whenNull.smt = whenNull.smt.assume(nullTest);
            state.smt = state.smt.assume(SmtFormula.nullCheck(variable, false));
        }
        whenNull.refine(variable, value.withNullness(FlowValue.Nullness.NULL, CHECKED_FOR_NULL, check));
        state.refine(
                variable, value.withNullness(FlowValue.Nullness.NOT_NULL, "значение уже проверено на null", check));
        if (nullness.verdict() != Verdict.UNKNOWN) {
            boolean alwaysNull = nullness.verdict() == Verdict.ALWAYS;
            reportConstant(
                    check,
                    alwaysNull == (check.getOperator() == BinaryExpr.Operator.EQUALS),
                    "это следует из условий пути. " + nullness.explanation());
            return alwaysNull ? new Branches(whenNull, null) : new Branches(null, state);
        }
        return new Branches(whenNull, state);
    }

    private boolean boxed(Expression expression, FlowState state) {
        String name = key(expression, state);
        return name != null && !primitiveTypes.containsKey(name);
    }

    public Branches splitComparison(BinaryExpr comparison, FlowState state) {
        Expression leftExpression = unwrap(comparison.getLeft());
        Expression rightExpression = unwrap(comparison.getRight());
        FlowValue left = evaluate(leftExpression, state);
        FlowValue right = evaluate(rightExpression, state);
        if (left.fp() != null || right.fp() != null) {
            if ((comparison.getOperator() == BinaryExpr.Operator.EQUALS
                            || comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
                    && boxed(leftExpression, state)
                    && boxed(rightExpression, state)) {
                return new Branches(state.copy(), state);
            }
            Boolean truth = FloatingValue.compare(left, comparison.getOperator(), right);
            if (truth == null) {
                return new Branches(state.copy(), state);
            }
            reportConstant(comparison, truth, "следует из значений операндов с плавающей точкой");
            return truth ? new Branches(state, null) : new Branches(null, state);
        }
        if (randomInputs != null && left.numeric() && right.numeric()
                && !(boxed(leftExpression, state) && boxed(rightExpression, state))) {
            Boolean result = RandomDraw.compare(comparison, randomInputs);
            if (result != null) {
                reportConstant(comparison, result, "генератор включает нижнюю и исключает верхнюю границу");
                return result ? new Branches(state, null) : new Branches(null, state);
            }
        }
        if (SearchIndex.isNotFoundConstant(rightExpression, right, left)) {
            right = FlowValue.number(-1, -1);
        } else if (SearchIndex.isNotFoundConstant(leftExpression, left, right)) {
            left = FlowValue.number(-1, -1);
        }
        if (!left.numeric() || !right.numeric()) {
            String x = key(leftExpression, state), y = key(rightExpression, state);
            Operator operator = comparison.getOperator();
            if (operator == Operator.EQUALS || operator == Operator.NOT_EQUALS) {
                if (x != null && left.isNullish() && FlowAccessPaths.isEnumConstant(rightExpression)) {
                    return compareEnum(comparison, state, x, left);
                }
                if (y != null && right.isNullish() && FlowAccessPaths.isEnumConstant(leftExpression)) {
                    return compareEnum(comparison, state, y, right);
                }
            }
            if (operator == Operator.EQUALS || operator == Operator.NOT_EQUALS) {
                if (x == null) {
                    x = state.heap.tracked(heapName(leftExpression, state));
                }
                if (y == null) {
                    y = state.heap.tracked(heapName(rightExpression, state));
                }
            }
            if (x != null
                    && y != null
                    && !primitiveTypes.containsKey(x)
                    && !primitiveTypes.containsKey(y)
                    && (operator == BinaryExpr.Operator.EQUALS || operator == BinaryExpr.Operator.NOT_EQUALS)) {
                FlowState equal = state.copy();
                boolean same = x.equals(y) || state.heap.same(x, y);
                boolean possible = equal.heap.assumeSame(x, y);
                if (!same) {
                    state.heap.assumeDistinct(x, y);
                }
                FlowInterpreter.Branches result = new Branches(possible ? equal : null, same ? null : state);
                return operator == BinaryExpr.Operator.EQUALS ? result : result.swapped();
            }
            return new Branches(state.copy(), state);
        }

        Expression a = subject(leftExpression);
        Expression b = subject(rightExpression);
        // Левый операнд вычислен до правого. В x < x++ левое значение уже не хранится в x.
        if (mayChange(a, rightExpression, state)
                || a.isBinaryExpr() && !accesses.assignedIn(rightExpression).isEmpty()) {
            a = null;
        }
        BinaryExpr.Operator op = comparison.getOperator();
        Fact linear = silent == 0 ? formulas.comparison(comparison, op, primitiveTypes) : null;
        Fact test = symbolic() ? linear : null;
        // Используем состояние до restrict. После него одна из проверок стала бы истинной по построению.
        Proof truth = test != null
                        && left.range().restrict(op, right.range()) != null
                        && left.range().restrict(negate(op), right.range()) != null
                ? prove(state, test)
                : Proof.UNKNOWN;
        SmtFormula.Comparison testRow = linear == null ? null : (SmtFormula.Comparison) linear.condition();
        Verdict outcome = truth.verdict();
        if (testRow != null && outcome == Verdict.UNKNOWN && !state.linear.rows().isEmpty()
                && (a instanceof BinaryExpr || b instanceof BinaryExpr || state.linear.relates(linear.inputs()))) {
            outcome = state.linear.classify(testRow, negate(op), state);
        }
        LinearDomain before = state.linear;
        FlowState whenTrue = outcome == Verdict.NEVER ? null : ranges.restrict(state.copy(), a, left, op, b, right);
        FlowState whenFalse = outcome == Verdict.ALWAYS ? null : ranges.restrict(state, a, left, negate(op), b, right);
        if (testRow != null) {
            SmtFormula.Comparison inverse = new SmtFormula.Comparison(testRow.left(), negate(op), testRow.right());
            if (whenTrue != null && !whenTrue.assumeAlternative(testRow)) {
                whenTrue = null;
            }
            if (whenFalse != null && !whenFalse.assumeAlternative(inverse)) {
                whenFalse = null;
            }
            if (whenTrue != null) {
                whenTrue.linear = before.assume(testRow, whenTrue);
            }
            if (whenFalse != null) {
                whenFalse.linear = before.assume(inverse, whenFalse);
            }
        }
        if (test != null) {
            if (whenTrue != null) {
                whenTrue.smt = whenTrue.smt.assume(test);
            }
            if (whenFalse != null) {
                whenFalse.smt = whenFalse.smt.assume(formulas.comparison(comparison, negate(op), primitiveTypes));
            }
        }
        if ((whenTrue == null) != (whenFalse == null)) {
            String reason = left.range().restrict(op, right.range()) != null
                            && left.range().restrict(negate(op), right.range()) != null
                    ? "это следует из предыдущих сравнений значений на этом пути"
                    : "'" + snippet(leftExpression) + "' здесь " + describeRange(left) + ", '"
                            + snippet(rightExpression) + "' — " + describeRange(right);
            if (truth.verdict() != Verdict.UNKNOWN) {
                reason = "это следует из условий пути. " + truth.explanation();
            }
            reportConstant(comparison, whenFalse == null, reason);
        }
        return new Branches(whenTrue, whenFalse);
    }

    // if ((pos = line.indexOf(':')) < 0), while ((line = reader.readLine()) != null): сравнивают значение, которое
    // только что присвоили переменной, - значит, проверка говорит и о самой переменной
    private Expression subject(Expression expression) {
        if (expression instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && assignment.getTarget().isNameExpr()) {
            return assignment.getTarget();
        }
        return expression;
    }

    private Branches compareEnum(BinaryExpr comparison, FlowState state, String key, FlowValue value) {
        FlowState equal = null;
        if (!value.isNull()) {
            equal = state.copy();
            equal.refine(key, value.withNullness(FlowValue.Nullness.NOT_NULL, "значение равно константе enum", comparison));
        }
        Branches branches = new Branches(equal, state);
        return comparison.getOperator() == Operator.EQUALS ? branches : branches.swapped();
    }

    private boolean mayChange(Expression left, Expression right, FlowState state) {
        if (right.isLiteralExpr() || right.isNameExpr()) {
            return false;
        }
        String subject = key(left, state);
        if (left instanceof FieldAccessExpr access && LENGTH.equals(access.getNameAsString())) {
            subject = key(access.getScope(), state);
        }
        return subject != null && accesses.assignedIn(right).contains(subject);
    }

    public static String symbol(Expression expression, FlowState state) {
        return FlowAccessPaths.symbol(expression, state);
    }

    public String describeRange(FlowValue value) {
        return value.isConstant() ? "всегда равно " + value.min() : "в диапазоне " + value.range();
    }

    private Branches splitInstanceOf(InstanceOfExpr instanceOf, FlowState state) {
        Expression checked = unwrap(instanceOf.getExpression());
        FlowValue value = evaluate(checked, state);
        if (value.isNull()) {
            reportConstant(
                    instanceOf, false, "'" + snippet(checked) + "' здесь всегда null: " + describe(checked, value));
            return new Branches(null, state);
        }
        FlowState whenTrue = state.copy();
        FlowValue matched =
                value.withNullness(FlowValue.Nullness.NOT_NULL, "значение прошло проверку instanceof", instanceOf);
        String variable = key(checked, whenTrue);
        if (variable != null) {
            whenTrue.refine(variable, matched);
        } else if (checked instanceof MethodCallExpr call && stableLibraryRead(call)) {
            whenTrue.learn(readExpression(call), matched, FlowAccesses.namesIn(call));
        }
        instanceOf
                .getPattern()
                .filter(pattern -> pattern instanceof TypePatternExpr)
                .map(pattern -> (TypePatternExpr) pattern)
                .ifPresent(pattern -> {
                    whenTrue.assign(pattern.getNameAsString(), matched);
                    // При instanceof в условии выхода (if (!(x instanceof T t)) return;) переменная нужна и дальше
                    state.assign(pattern.getNameAsString(), FlowValue.unknown());
                });
        return new Branches(whenTrue, state);
    }

    // Булева переменная в условии
    private Branches splitFlag(String variable, Expression name, FlowState state) {
        FlowValue value = state.get(variable);
        checkUnboxing(name, value);
        if (value.isConstant(1) || value.isConstant(0)) {
            boolean isTrue = value.isConstant(1);
            // О флаге-переключателе (boolean debug = false) и о накоплении (valid = valid && check()) не сообщаем:
            // так пишут нарочно
            deathReason = "переменная '" + variable + "' на строке " + lineOf(name) + " всегда " + isTrue;
            return isTrue ? new Branches(state, null) : new Branches(null, state);
        }
        if (!value.numeric()) {
            return new Branches(state.copy(), state);
        }
        FlowState whenTrue = state.copy();
        if (symbolic() && !variable.startsWith(THIS) && BOOLEAN_TYPE.equals(primitiveTypes.get(variable))) {
            whenTrue.smt = whenTrue.smt.assume(SmtFormula.flag(variable, SmtFormula.Kind.FLAG, true));
            state.smt = state.smt.assume(SmtFormula.flag(variable, SmtFormula.Kind.FLAG, false));
        }
        whenTrue.refine(variable, value.withRange(1, 1));
        state.refine(variable, value.withRange(0, 0));
        return new Branches(whenTrue.propagateBounds() ? whenTrue : null, state.propagateBounds() ? state : null);
    }

    // if (list.isEmpty()), if (optional.isPresent()): в каждой ветке ответ известен
    private void learnEmptiness(MethodCallExpr call, FlowState whenTrue, FlowState whenFalse) {
        EmptyPredicates predicate = EmptyPredicates.resolve(call);
        if (predicate.sizeTest()) {
            FlowEmptiness.learn(call, predicate, whenTrue, whenFalse);
            return;
        }
        Optional<String> receiver = receiverOf(call);
        if (receiver.isEmpty() || !call.getArguments().isEmpty()) {
            return;
        }
        Set<String> names = FlowAccesses.namesIn(call.getScope().get());
        String reason = "проверено вызовом " + call.getNameAsString() + "()";
        if (IS_EMPTY.equals(call.getNameAsString())) {
            learnSize(receiver.get(), FlowValue.number(0, 0).withReason(reason, call), names, whenTrue);
            learnSize(receiver.get(), FlowValue.number(1, FlowValue.MAX).withReason(reason, call), names, whenFalse);
            whenTrue.learn(
                    receiver.get() + IS_PRESENT_CALL, FlowValue.number(0, 0).withReason(reason, call), names);
            whenFalse.learn(
                    receiver.get() + IS_PRESENT_CALL, FlowValue.number(1, 1).withReason(reason, call), names);
        } else if (IS_PRESENT.equals(call.getNameAsString())) {
            learnPresence(receiver.get(), true, reason, call, names, whenTrue);
            learnPresence(receiver.get(), false, reason, call, names, whenFalse);
        }
    }

    // Вызов в условии: isBlank(x), Objects.nonNull(x), "text".equals(x) говорят, равен ли x null
    private Branches splitCall(MethodCallExpr call, FlowState state) {
        FlowValue result = evaluate(call, state);
        String method = call.getNameAsString();
        if ((NON_NULL.equals(method) || IS_NULL.equals(method)) && call.getArguments().size() == 1) {
            Expression argument = unwrap(call.getArgument(0));
            String variable = key(argument, state);
            if (variable != null && standardNullPredicate(call, state)) {
                FlowValue value = state.get(variable);
                boolean nonNull = NON_NULL.equals(method);
                if (value.isNotNull() || value.isNull()) {
                    if (value.dereferenced()) {
                        reportLateNullCheck(call, argument, value, nonNull);
                    }
                    return value.isNotNull() == nonNull ? new Branches(state, null) : new Branches(null, state);
                }
            }
        }
        if (result.isConstant(1) || result.isConstant(0)) {
            // Ответ известен заранее: коллекция только что создана пустой, элемент только что добавлен
            if (!result.reason().isEmpty()) {
                reportConstant(call, result.isConstant(1), describeFact(result));
            }
            return result.isConstant(1) ? new Branches(state, null) : new Branches(null, state);
        }

        FlowState whenTrue = state.copy();
        FlowState whenFalse = state;
        Optional<FlowSummary> summary = Optional.ofNullable(lastSummaries.get(call));
        MethodContract contract = summary.map(FlowSummary::contract).orElse(MethodContract.EMPTY);
        if (summary.isEmpty()) {
            resources.refine(call, whenTrue, whenFalse);
        }
        int check = floatingCheck(call);
        if (check != 0 && summary.isEmpty() && key(call.getScope().get(), state) == null) {
            String name = key(call.getArgument(0), state);
            if (name != null && state.get(name).fp() != null) {
                FloatingValue number = state.get(name).fp();
                FloatingValue yes = number.refine(check, true);
                FloatingValue no = number.refine(check, false);
                if (yes != null) {
                    whenTrue.refine(name, FlowValue.floating(yes));
                }
                if (no != null) {
                    whenFalse.refine(name, FlowValue.floating(no));
                }
                return new Branches(yes == null ? null : whenTrue, no == null ? null : whenFalse);
            }
        }
        SmtFormula.Comparison predicate = callPredicates.get(call);
        if (predicate != null) {
            Fact fact = SymbolicSummary.fact(predicate);
            Proof truth = prove(state, fact);
            if (fact != null) {
                whenTrue.smt = whenTrue.smt.assume(fact);
                whenFalse.smt = whenFalse.smt.assume(SymbolicSummary.fact(
                        new SmtFormula.Comparison(predicate.left(), negate(predicate.op()), predicate.right())));
            }
            if (truth.verdict() != Verdict.UNKNOWN) {
                boolean positive = truth.verdict() == Verdict.ALWAYS;
                reportConstant(call, positive, truth.explanation());
                return positive ? new Branches(whenTrue, null) : new Branches(null, whenFalse);
            }
        }
        for (int index = 0; index < call.getArguments().size(); index++) {
            Expression argument = unwrap(call.getArgument(index));
            String variable = key(argument, state);
            if (variable == null) {
                learnCheckedExpression(call, index, argument, summary.isEmpty(), whenTrue, whenFalse);
                continue;
            }
            if (changedLater(call, index, state)) {
                continue;
            }
            if (contract.whenTrue().containsKey(index)) {
                narrow(whenTrue, argument, FlowValue.number(contract.whenTrue().get(index)));
            }
            if (contract.whenFalse().containsKey(index)) {
                narrow(
                        whenFalse,
                        argument,
                        FlowValue.number(contract.whenFalse().get(index)));
            }
            Boolean resultForNull =
                    summary.isPresent() ? summary.get().resultForNullParam().get(index) : null;
            // Свой isNotEmpty(array), который проверяет null через два других метода: сводка этого не видит,
            // а имя говорит то же, что и у библиотечного
            if (resultForNull == null
                    && !(summary.isPresent()
                            && summary.get().dereferencedParams().contains(index))) {
                resultForNull = libraryResultForNull(call, method, index, state);
            }
            if (resultForNull == null) {
                continue;
            }
            // Для null метод вернул бы resultForNull - значит, при другом ответе значение не null
            FlowState notNullState = resultForNull ? whenFalse : whenTrue;
            notNullState.refine(
                    variable,
                    notNullState
                            .get(variable)
                            .withNullness(FlowValue.Nullness.NOT_NULL, "значение проверено вызовом " + method, call));
            if (summary.isEmpty() && (IS_NULL.equals(method) || NON_NULL.equals(method))) {
                FlowState nullState = resultForNull ? whenTrue : whenFalse;
                nullState.refine(
                        variable,
                        nullState.get(variable).withNullness(FlowValue.Nullness.NULL, CHECKED_FOR_NULL, call));
            }
        }
        learnEmptiness(call, whenTrue, whenFalse);
        return new Branches(whenTrue, whenFalse);
    }

    // if (Objects.nonNull(event.getMessage())) { handle(event.getMessage()); }: проверено не имя, а выражение.
    // О нем запоминается факт, как и после event.getMessage() != null
    private void learnCheckedExpression(
            MethodCallExpr call,
            int index,
            Expression argument,
            boolean isLibraryCheck,
            FlowState whenTrue,
            FlowState whenFalse) {
        if (!isLibraryCheck || !(argument instanceof MethodCallExpr || argument instanceof FieldAccessExpr
                || argument instanceof NameExpr)) {
            return;
        }
        Boolean resultForNull = libraryResultForNull(call, call.getNameAsString(), index, whenTrue);
        if (resultForNull == null) {
            return;
        }
        FlowState notNullState = resultForNull ? whenFalse : whenTrue;
        if (VolatileRead.checked(argument, readExpression(argument), call, notNullState)
                || argument instanceof NameExpr || !isRepeatableRead(argument)) {
            return;
        }
        notNullState.learn(
                readExpression(argument),
                FlowValue.unknown()
                        .withNullness(
                                FlowValue.Nullness.NOT_NULL,
                                "значение проверено вызовом " + call.getNameAsString(),
                                call),
                FlowAccesses.namesIn(argument));
    }

    // Повторный вызов даст то же значение: геттер, чтение по ключу, queue.peek(). reader.readLine(), queue.poll(),
    // iterator.next() каждый раз отдают новое - проверка одного вызова ничего не говорит о следующем
    private boolean isRepeatableRead(Expression expression) {
        return expression
                .findFirst(MethodCallExpr.class, call -> {
                    String name = call.getNameAsString();
                    FlowSummary summary = lastSummaries.get(call);
                    return summary != null && summary.changesObjects()
                            || !name.startsWith(PEEK) && ADVANCING_CALL.matcher(name).matches();
                })
                .isEmpty();
    }

    /**
     * @return что вернет библиотечный метод-проверка для null в этом аргументе; null - неизвестно
     */
    private Boolean libraryResultForNull(MethodCallExpr call, String method, int index, FlowState state) {
        if (EQUALS_METHODS.contains(method)
                && call.getScope().isPresent()
                && call.getArguments().size() == 1) {
            return false;
        }
        EmptyPredicates predicate = EmptyPredicates.resolve(call);
        if (predicate != EmptyPredicates.UNKNOWN) {
            return predicate.resultForNull(call.getArguments().size());
        }
        if (index > 0 || !isStaticStyle(call, state) || call.getArguments().size() > 1
                && (method.equals("isAllBlank") || method.equals("isAllEmpty"))) {
            return null;
        }
        if (FlowLibrary.isTrueForNull(method)) {
            return true;
        }
        return FlowLibrary.isFalseForNull(method) ? false : null;
    }

    public boolean standardNullPredicate(MethodCallExpr call, FlowState state) {
        Expression scope = call.getScope().orElse(null);
        return scope != null && ("java.util.Objects".equals(scope.toString())
                || scope instanceof NameExpr name && "Objects".equals(name.getNameAsString())
                && key(scope, state) == null && LibraryTypes.imported(scope, "java.util.Objects", "Objects"));
    }

    public boolean reportLateNullCheck(Expression check, Expression checked, FlowValue value, boolean trueForNonNull) {
        Node access = value.origin();
        if (!value.dereferenced() || access == null || !(checked instanceof NameExpr)
                || lineOf(access) > lineOf(check)
                || Nodes.enclosingCallable(check).orElse(null) != Nodes.enclosingCallable(access).orElse(null)
                || CodeContexts.isCaught(access, NULL_POINTER)) {
            return false;
        }
        if (access instanceof MethodCallExpr call
                && Types.bytecodeMethod(call).filter(declaration -> declaration.isStatic()).isPresent()) {
            return false;
        }
        deathReason = "условие '" + snippet(check) + "' на строке " + lineOf(check) + " всегда "
                + (trueForNonNull ? "истинно" : "ложно");
        if (quietConditions == 0) {
            // Если обращение управляет выбором ветви, само условие опасно уже при входе.
            // Для отдельного вычисления сохраняем обычную позицию проверки с постоянным результатом.
            boolean inCondition = access.findAncestor(IfStmt.class)
                    .filter(branch -> branch.getCondition() == access || Nodes.isInside(access, branch.getCondition()))
                    .isPresent();
            report(FlowAnalysis.Kind.CONSTANT_CONDITION, inCondition ? access : check,
                    "Обращение '" + snippet(access) + "' на строке " + lineOf(access)
                            + " выполняется до проверки '" + snippet(check)
                            + "' на строке " + lineOf(check) + ". При null возникнет NullPointerException. "
                            + "Проверьте значение до обращения.", Confidence.PROBABLE, inCondition ? check : access);
        }
        return true;
    }

    private void reportConstant(Expression condition, boolean alwaysTrue, String reason) {
        deathReason = "условие '" + snippet(condition) + "' на строке " + lineOf(condition) + " всегда "
                + (alwaysTrue ? "истинно" : "ложно");
        if (quietConditions > 0) {
            return;
        }
        report(
                FlowAnalysis.Kind.CONSTANT_CONDITION,
                condition,
                "Условие '" + snippet(condition) + "' всегда " + (alwaysTrue ? "истинно" : "ложно") + ": " + reason
                        + "; либо проверка лишняя, либо в ней ошибка и проверяться должно что-то другое");
    }

    // --------------------------------------------------------------------------------------- вспомогательное

    private void report(FlowAnalysis.Kind kind, Node node, String message) {
        report(kind, node, message, null);
    }

    /**
     * @param confidence уверенность именно этой находки; null - как у правила
     */
    private void report(FlowAnalysis.Kind kind, Node node, String message, Confidence confidence) {
        report(kind, node, message, confidence, null);
    }

    public boolean canReport() {
        return reporting && silent == 0 && (context == null || lambdaDepth == 0);
    }

    public void report(FlowAnalysis.Kind kind, Node node, String message, Confidence confidence, Node origin) {
        if (canReport()) {
            findings.add(new FlowAnalysis.Finding(kind, node, message, confidence, null, origin));
        }
    }

    // Объекты, у которых внутри узла вызывают методы либо которые передают аргументом: о них больше ничего не известно
    private void forgetTouched(Node node, FlowState state) {
        // items.forEach(result::add): объект изменят через ссылку на метод
        node.walk(
                MethodReferenceExpr.class,
                reference -> state.forgetFactsOf(reference.getScope().toString()));
        node.walk(MethodCallExpr.class, call -> {
            receiverOf(call)
                    .filter(receiver -> !FlowLibrary.isQuery(call.getNameAsString()))
                    .ifPresent(state::forgetFactsOf);
            for (Expression argument : call.getArguments()) {
                Expression value = unwrap(argument);
                if (value.isNameExpr() || value.isFieldAccessExpr()) {
                    state.forgetFactsOf(value.toString());
                }
            }
        });
    }

    private Expression unwrap(Expression expression) {
        Expression current = expression;
        while (current instanceof EnclosedExpr enclosed) {
            current = enclosed.getInner();
        }
        return current;
    }

    private static final int SNIPPET_LENGTH = 60;

    private String snippet(Node node) {
        String text = node.toString().replaceAll("\\s+", " ");
        return text.length() <= SNIPPET_LENGTH ? text : text.substring(0, SNIPPET_LENGTH) + "...";
    }

    private int lineOf(Node node) {
        return node.getBegin().map(position -> position.line).orElse(0);
    }

    public static Map<Integer, FlowValue> nullParameter(int index, Parameter parameter) {
        return FlowInitialValues.nullParameter(index, parameter);
    }

    public static Map<Integer, FlowValue> nonNullParameter(int index, Parameter parameter) {
        return FlowInitialValues.nonNullParameter(index, parameter);
    }
}
