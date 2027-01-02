package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtBackend.Verdict;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import com.microsoft.z3.*;
import java.util.*;
import ru.akvine.zond.rules.flow.ArrayTheory.Memory;
import ru.akvine.zond.rules.support.Nodes;

/**
 * Запрос по конкретному делителю или индексу. Собираем только путь до операции, не храним нативные
 * объекты в сводках. Неподдерживаемые изменения памяти прерывают запрос.
 */
final class TheoryProbe {
    private final Context z;
    private final Solver solver;
    private final int timeoutMillis;
    private final Map<String, BitVecExpr> ints = new HashMap<>();
    private final Set<String> uninitialized = new HashSet<>();
    private final Map<String, FPExpr> floats = new HashMap<>();
    private final Map<String, SeqExpr<CharSort>> strings = new HashMap<>();
    private final Map<SeqExpr<CharSort>, BitVecExpr> lengths = new HashMap<>();
    private final Map<SeqExpr<CharSort>, BitVecExpr> textInputs = new HashMap<>();
    private boolean contentsRequired;
    private final Map<String, Memory> arrays = new HashMap<>();
    private final Map<String, CollectionState> containers = new HashMap<>();

    private static final class CollectionState {
        final boolean list;
        final boolean stringKey;
        final List<Expr<?>> keys = new ArrayList<>();
        final List<BitVecExpr> values = new ArrayList<>();

        public CollectionState(boolean list, boolean stringKey) {
            this.list = list;
            this.stringKey = stringKey;
        }
    }

    private final List<BoolExpr> path = new ArrayList<>();
    private final List<BoolExpr> branchDefinitions = new ArrayList<>();
    private int refinements;
    private boolean incomplete;
    private boolean queried;
    private boolean constructionLimit;
    private static final int MAX_REFINEMENTS = 3;
    private final BitVecSort word;
    private int budget = 100;

    private ArrayTheory arrayTheory;

    private static final class Unsupported extends RuntimeException {
        public Unsupported() {
            super(null, null, false, false);
        }
    }

    public TheoryProbe(Context context, int timeout) {
        z = context;
        timeoutMillis = timeout;
        word = z.mkBitVecSort(32);
        solver = z.mkSolver();
        Params params = z.mkParams();
        params.add("timeout", timeout);
        solver.setParameters(params);
    }

    public Verdict violation(CallableDeclaration<?> method, Expression place, boolean floating) {
        try {
            ProbeSlice slice = new ProbeSlice(place);
            List<Runnable> steps = new ArrayList<>();
            Node child = place;
            for (Node parent = child.getParentNode().orElse(null);
                    parent != method;
                    parent = child.getParentNode().orElse(null)) {
                if (steps.size() > 24) {
                    throw limitExceeded();
                }
                if (parent == null) {
                    throw new Unsupported();
                }
                if (parent instanceof BlockStmt block) {
                    List<Statement> previous = slice.preceding(block, child);
                    steps.add(() -> previous.forEach(this::statement));
                } else if (parent instanceof IfStmt branch) {
                    slice.include(branch.getCondition());
                    boolean positive = branch.getThenStmt() == child;
                    if (!positive && branch.getElseStmt().orElse(null) != child) {
                        throw new Unsupported();
                    }
                    steps.add(() -> {
                        BoolExpr test = condition(branch.getCondition());
                        path.add(positive ? test : z.mkNot(test));
                    });
                } else if (!(parent instanceof ReturnStmt || parent instanceof EnclosedExpr)) {
                    throw new Unsupported();
                }
                child = parent;
            }
            declareInputs(method, slice);
            Collections.reverse(steps);
            steps.forEach(Runnable::run);
            BoolExpr goal = violation(place, floating);
            if (contentsRequired) {
                for (Map.Entry<SeqExpr<CharSort>, BitVecExpr> input : textInputs.entrySet()) {
                    IntExpr actual = z.mkLength(input.getKey());
                    path.add(z.mkLe(actual, z.mkInt(Integer.MAX_VALUE)));
                    path.add(z.mkEq(input.getValue(), z.mkInt2BV(32, actual)));
                }
            }
            solver.add(path.toArray(BoolExpr[]::new));
            Status yes = check(goal);
            return yes == Status.UNKNOWN ? Verdict.UNKNOWN : Z3Backend.verdict(yes, check(z.mkNot(goal)));
        } catch (Unsupported | NumberFormatException ignored) {
            return Verdict.UNKNOWN;
        }
    }

    public void declareInputs(CallableDeclaration<?> method, ProbeSlice slice) {
        for (Parameter parameter : method.getParameters()) {
            String name = parameter.getNameAsString();
            if (parameter.isVarArgs() || !slice.needs(name)) {
                continue;
            }
            String type = parameter.getTypeAsString();
            switch (type) {
                case "int" -> ints.put(name, z.mkBVConst(name, 32));
                case "float", "double" -> floats.put(
                        name, (FPExpr) z.mkConst(name, type.equals("float") ? z.mkFPSort32() : z.mkFPSort64()));
                case "String", "java.lang.String" -> {
                    SeqExpr<CharSort> text = (SeqExpr<CharSort>) z.mkConst(name, z.mkStringSort());
                    strings.put(name, text);
                    // Если важна только длина, любое неотрицательное int достижимо в модели строки.
                    BitVecExpr size = z.mkBVConst(name + ".length", 32);
                    path.add(z.mkBVSGE(size, bv(0)));
                    lengths.put(text, size);
                    textInputs.put(text, size);
                }
                case "int[]" -> {
                    if (arrayTheory().full()) {
                        throw limitExceeded();
                    }
                    arrays.put(name, arrayTheory().input(name, path));
                }
            }
        }
    }

    private BoolExpr violation(Expression place, boolean floating) {
        if (place instanceof ArrayAccessExpr cell) {
            Memory memory = array(cell.getName());
            return z.mkNot(z.mkBVULT(integer(cell.getIndex()), memory.size));
        }
        if (place instanceof MethodCallExpr call) {
            SeqExpr<CharSort> text = string(call.getScope().orElseThrow(Unsupported::new));
            BitVecExpr length = length(text);
            BitVecExpr start = integer(call.getArgument(0));
            String operation = call.getNameAsString();
            if (operation.equals("charAt") || operation.equals("codePointAt")) {
                return z.mkNot(z.mkBVULT(start, length));
            }
            if (operation.equals("codePointBefore")) {
                return z.mkNot(z.mkAnd(z.mkBVULT(z.mkBV(0, 32), start), z.mkBVULE(start, length)));
            }
            if (!operation.equals("substring") && !operation.equals("subSequence")) {
                throw new Unsupported();
            }
            BitVecExpr end = call.getArguments().size() == 2 ? integer(call.getArgument(1)) : length;
            return z.mkNot(z.mkAnd(z.mkBVULE(start, end), z.mkBVULE(end, length)));
        }
        if (!(place instanceof BinaryExpr op)) {
            throw new Unsupported();
        }
        Expression left = op.getLeft();
        if (left.findFirst(AssignExpr.class).isPresent()
                || left.findFirst(MethodCallExpr.class).isPresent()
                || left.findFirst(ObjectCreationExpr.class).isPresent()
                || left.findFirst(
                                UnaryExpr.class,
                                u -> u.isPostfix()
                                        || u.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT
                                        || u.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT)
                        .isPresent()) {
            throw new Unsupported();
        }
        // Java вычисляет левую часть раньше знаменателя. Не доказываем ошибку
        // деления на пути, который уже завершился исключением.
        if (left.findFirst(ArrayAccessExpr.class).isPresent()
                || left.findFirst(BinaryExpr.class, nested -> nested.getOperator() == BinaryExpr.Operator.DIVIDE
                        || nested.getOperator() == BinaryExpr.Operator.REMAINDER).isPresent()) {
            integer(left);
        }
        return floating ? z.mkFPIsZero(fp(op.getRight())) : z.mkEq(integer(op.getRight()), bv(0));
    }

    public int refinements() {
        return refinements;
    }

    public boolean incomplete() {
        return incomplete;
    }

    public boolean constructionLimit() {
        return constructionLimit;
    }

    private void consumeStep() {
        if (--budget < 0) {
            throw limitExceeded();
        }
    }

    private Unsupported limitExceeded() {
        incomplete = true;
        constructionLimit = true;
        return new Unsupported();
    }

    public boolean lengthOnly() {
        return !textInputs.isEmpty() && !contentsRequired;
    }

    public boolean queried() {
        return queried;
    }

    private Status check(BoolExpr goal) {
        long start = System.nanoTime();
        solver.push();
        try {
            Status result = checkModel(goal, start);
            incomplete = result == Status.UNKNOWN;
            return result;
        } finally {
            if (incomplete) {
                solver.reset();
            } else {
                solver.pop();
            }
        }
    }

    private Status checkModel(BoolExpr goal, long start) {
        solver.add(new BoolExpr[] {goal});
        for (int pass = 0; pass <= MAX_REFINEMENTS; pass++) {
            if (!branchDefinitions.isEmpty()) {
                long elapsed = (System.nanoTime() - start) / 1_000_000L;
                if (elapsed >= timeoutMillis) {
                    return Status.UNKNOWN;
                }
                Params limits = z.mkParams();
                limits.add("timeout", timeoutMillis - (int) elapsed);
                solver.setParameters(limits);
            }
            queried = true;
            Status status = solver.check();
            if (status != Status.SATISFIABLE) {
                return status;
            }
            Model model = solver.getModel();
            for (BoolExpr clause : solver.getAssertions()) {
                if (!model.eval(clause, true).isTrue()) {
                    return Status.UNKNOWN;
                }
            }
            if (branchDefinitions.isEmpty()) {
                return status;
            }
            // Сначала результат ветвления свободен. Контрпример должен пройти
            // все реальные присваивания. Нарушенные равенства уточняют запрос.
            List<BoolExpr> violated = branchDefinitions.stream()
                    .filter(clause -> !model.eval(clause, true).isTrue())
                    .toList();
            if (violated.isEmpty()) {
                return status;
            }
            if (pass == MAX_REFINEMENTS) {
                return Status.UNKNOWN;
            }
            List<BoolExpr> learned = pass == MAX_REFINEMENTS - 1 ? branchDefinitions : violated;
            solver.add(learned.toArray(BoolExpr[]::new));
            refinements++;
        }
        return Status.UNKNOWN;
    }

    public static AssignExpr assignment(Statement statement) {
        if (statement instanceof BlockStmt block && block.getStatements().size() == 1) {
            statement = block.getStatement(0);
        }
        if (statement instanceof ExpressionStmt line
                && line.getExpression() instanceof AssignExpr write
                && write.getOperator() == AssignExpr.Operator.ASSIGN
                && write.getTarget().isNameExpr()) {
            return write;
        }
        throw new Unsupported();
    }

    public void defineBranchValue(IfStmt branch) {
        AssignExpr yes = assignment(branch.getThenStmt());
        AssignExpr no = branch.getElseStmt().map(TheoryProbe::assignment).orElse(null);
        String name = yes.getTarget().asNameExpr().getNameAsString();
        boolean assignedBothWays = no != null && no.getTarget().equals(yes.getTarget());
        if (no != null && !assignedBothWays
                || !ints.containsKey(name) && !(assignedBothWays && uninitialized.contains(name))) {
            throw new Unsupported();
        }
        BoolExpr condition = condition(branch.getCondition());
        BitVecExpr merged = (BitVecExpr) z.mkFreshConst(name, word);
        defineArm(merged, condition, yes.getValue());
        if (no == null) {
            branchDefinitions.add(z.mkImplies(z.mkNot(condition), z.mkEq(merged, ints.get(name))));
        } else {
            defineArm(merged, z.mkNot(condition), no.getValue());
        }
        uninitialized.remove(name);
        ints.put(name, merged);
    }

    public void defineArm(BitVecExpr merged, BoolExpr guard, Expression source) {
        int start = path.size();
        BitVecExpr value = integer(source);
        // Например, проверка границ массива нужна лишь на ветви, где его читают.
        for (int i = start; i < path.size(); i++) {
            path.set(i, z.mkImplies(guard, path.get(i)));
        }
        branchDefinitions.add(z.mkImplies(guard, z.mkEq(merged, value)));
    }

    private void statement(Statement statement) {
        consumeStep();
        if (statement instanceof IfStmt guard && guard.getElseStmt().isEmpty()) {
            Statement yes = guard.getThenStmt();
            if (yes instanceof BlockStmt b && b.getStatements().size() == 1) {
                yes = b.getStatement(0);
            }
            if (yes.isReturnStmt() || yes.isThrowStmt()) {
                path.add(z.mkNot(condition(guard.getCondition())));
                return;
            }
        }
        if (statement instanceof IfStmt branch) {
            defineBranchValue(branch);
            return;
        }
        if (!(statement instanceof ExpressionStmt s)) {
            throw new Unsupported();
        }
        if (s.getExpression() instanceof VariableDeclarationExpr vars) {
            for (VariableDeclarator variable : vars.getVariables()) {
                String name = variable.getNameAsString();
                if (variable.getTypeAsString().equals("int") && variable.getInitializer().isEmpty()) {
                    uninitialized.add(name);
                    continue;
                }
                Expression expr = variable.getInitializer().map(Nodes::unwrap).orElseThrow(Unsupported::new);
                if (expr.isNameExpr() && containers.containsKey(expr.toString())) {
                    containers.put(name, containers.get(expr.toString()));
                    continue;
                }
                if (expr instanceof ObjectCreationExpr object
                        && object.getArguments().isEmpty()
                        && object.getAnonymousClassBody().isEmpty()
                        && Set.of("ArrayList", "HashMap", "LinkedHashMap")
                                .contains(object.getType().getNameAsString())) {
                    String type = (variable.getType().isVarType() ? object.getTypeAsString() : variable.getTypeAsString())
                            .replace("java.util.", "")
                            .replace("java.lang.", "")
                            .replace(" ", "");
                    boolean list = object.getType().getNameAsString().equals("ArrayList");
                    if (list
                            ? !type.endsWith("List<Integer>")
                            : !type.endsWith("Map<Integer,Integer>") && !type.endsWith("Map<String,Integer>")) {
                        throw new Unsupported();
                    }
                    containers.put(name, new CollectionState(list, type.endsWith("Map<String,Integer>")));
                    continue;
                }
                switch (variable.getTypeAsString()) {
                    case "int" -> ints.put(name, integer(expr));
                    case "String" -> strings.put(name, string(expr));
                    case "int[]" -> {
                        if (expr instanceof ArrayCreationExpr creation
                                && creation.getLevels().size() == 1
                                && creation.getLevels().get(0).getDimension().isPresent()) {
                            BitVecExpr size = integer(
                                    creation.getLevels().get(0).getDimension().orElseThrow());
                            path.add(z.mkBVSGE(size, bv(0)));
                            arrays.put(name, arrayTheory().allocate(size));
                        } else {
                            arrays.put(name, reference(expr));
                        }
                    }
                    case "float", "double" -> {
                        FPExpr value = fp(expr);
                        if (!value.getSort()
                                .equals(variable.getTypeAsString().equals("float") ? z.mkFPSort32() : z.mkFPSort64())) {
                            throw new Unsupported();
                        }
                        floats.put(name, value);
                    }
                    default -> throw new Unsupported();
                }
            }
        } else if (s.getExpression() instanceof MethodCallExpr call) {
            TheoryProbe.CollectionState data = collection(call);
            if (data == null || data.values.size() >= 24) {
                throw new Unsupported();
            }
            if (data.list
                    && call.getNameAsString().equals("add")
                    && call.getArguments().size() == 1) {
                data.keys.add(bv(data.values.size()));
                data.values.add(integer(call.getArgument(0)));
            } else if (!data.list
                    && call.getNameAsString().equals("put")
                    && call.getArguments().size() == 2) {
                data.keys.add(key(data, call.getArgument(0)));
                data.values.add(integer(call.getArgument(1)));
            } else {
                throw new Unsupported();
            }
        } else if (s.getExpression() instanceof AssignExpr a && a.getOperator() == AssignExpr.Operator.ASSIGN) {
            if (a.getTarget() instanceof ArrayAccessExpr cell) {
                Memory memory = array(cell.getName());
                BitVecExpr index = index(cell, memory);
                arrayTheory().store(memory, index, integer(a.getValue()));
            } else if (a.getTarget() instanceof NameExpr target && arrays.containsKey(target.getNameAsString())) {
                arrays.put(target.getNameAsString(), reference(a.getValue()));
            } else if (a.getTarget() instanceof NameExpr target
                    && (ints.containsKey(target.getNameAsString()) || uninitialized.contains(target.getNameAsString()))) {
                String name = target.getNameAsString();
                ints.put(name, integer(a.getValue()));
                uninitialized.remove(name);
            } else if (a.getTarget().isNameExpr()
                    && strings.containsKey(a.getTarget().toString())) {
                strings.put(a.getTarget().toString(), string(a.getValue()));
            } else {
                throw new Unsupported();
            }
        } else {
            throw new Unsupported();
        }
    }

    private CollectionState collection(MethodCallExpr call) {
        return call.getScope()
                .filter(Expression::isNameExpr)
                .map(e -> containers.get(e.toString()))
                .orElse(null);
    }

    private Expr<?> key(CollectionState data, Expression expr) {
        if (data.stringKey) {
            contentsRequired = true;
            return string(expr);
        }
        return integer(expr);
    }

    private BoolExpr contains(CollectionState data, Expr<?> key) {
        return z.mkOr(data.keys.stream().map(k -> z.mkEq(k, key)).toArray(BoolExpr[]::new));
    }

    private BitVecExpr lookup(CollectionState data, MethodCallExpr call) {
        String method = call.getNameAsString();
        if (data.list && method.equals("size") && call.getArguments().isEmpty()) {
            return bv(data.values.size());
        }
        boolean fallback = !data.list
                && method.equals("getOrDefault")
                && call.getArguments().size() == 2;
        if (!fallback && !(method.equals("get") && call.getArguments().size() == 1)) {
            throw new Unsupported();
        }
        Expr<?> index = key(data, call.getArgument(0));
        if (!fallback) {
            path.add(contains(data, index));
        }
        BitVecExpr result = fallback ? integer(call.getArgument(1)) : bv(0);
        for (int i = 0; i < data.keys.size(); i++) {
            result = (BitVecExpr) z.mkITE(z.mkEq(index, data.keys.get(i)), data.values.get(i), result);
        }
        return result;
    }

    public ArrayTheory arrayTheory() {
        if (arrayTheory == null) {
            arrayTheory = new ArrayTheory(z, word);
        }
        return arrayTheory;
    }

    public Memory array(Expression expr) {
        Memory memory = reference(expr);
        if (!memory.local) {
            path.add(z.mkNot(z.mkEq(memory.identity, bv(0))));
        }
        return memory;
    }

    public Memory reference(Expression expr) {
        Expression value = Nodes.unwrap(expr);
        Memory result = value instanceof NameExpr name ? arrays.get(name.getNameAsString()) : null;
        if (result == null) {
            throw new Unsupported();
        }
        return result;
    }

    private BitVecExpr index(ArrayAccessExpr cell, Memory memory) {
        BitVecExpr index = integer(cell.getIndex());
        path.add(z.mkBVULT(index, memory.size));
        return index;
    }

    private BitVecExpr bv(int n) {
        return z.mkBV(n, 32);
    }

    private BitVecExpr integer(Expression raw) {
        consumeStep();
        Expression e = Nodes.unwrap(raw);
        if (e instanceof IntegerLiteralExpr i) {
            return bv(i.asNumber().intValue());
        }
        if (e instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.MINUS) {
            return z.mkBVNeg(integer(u.getExpression()));
        }
        if (e instanceof NameExpr n && ints.containsKey(n.getNameAsString())) {
            return ints.get(n.getNameAsString());
        }
        if (e instanceof ArrayAccessExpr a) {
            Memory m = array(a.getName());
            return (BitVecExpr) z.mkSelect(m.data, index(a, m));
        }
        if (e instanceof FieldAccessExpr f && f.getNameAsString().equals("length")) {
            return array(f.getScope()).size;
        }
        if (e instanceof MethodCallExpr c && collection(c) != null) {
            return lookup(collection(c), c);
        }
        if (e instanceof MethodCallExpr c
                && c.getNameAsString().equals("indexOf")
                && c.getArguments().size() == 1) {
            SeqExpr<CharSort> text = string(c.getScope().orElseThrow(Unsupported::new));
            contentsRequired = true;
            SeqExpr<CharSort> needle = string(c.getArgument(0));
            if (requiresPrefix(text, needle)) {
                return bv(0);
            }
            return z.mkInt2BV(32, z.mkIndexOf(text, needle, z.mkInt(0)));
        }
        if (e instanceof MethodCallExpr call
                && call.getNameAsString().equals("length")
                && call.getArguments().isEmpty()) {
            return length(string(call.getScope().orElseThrow(Unsupported::new)));
        }
        if (e instanceof BinaryExpr b) {
            BitVecExpr a = integer(b.getLeft());
            BitVecExpr c = integer(b.getRight());
            return switch (b.getOperator()) {
                case PLUS -> z.mkBVAdd(a, c);
                case MINUS -> z.mkBVSub(a, c);
                case MULTIPLY -> z.mkBVMul(a, c);
                default -> throw new Unsupported();
            };
        }
        throw new Unsupported();
    }

    /** Только конъюнкты на текущем пути обязательны. Для || и отрицаний решение остаётся у SMT. */
    private boolean requiresPrefix(SeqExpr<CharSort> text, SeqExpr<CharSort> needle) {
        BoolExpr prefix = z.mkPrefixOf(needle, text);
        BoolExpr equal = z.mkEq(text, needle);
        BoolExpr reversed = z.mkEq(needle, text);
        Deque<Expr<?>> required = new ArrayDeque<>(path);
        int limit = 512;
        while (!required.isEmpty() && limit-- > 0) {
            Expr<?> condition = required.removeFirst();
            if (condition.equals(prefix) || condition.equals(equal) || condition.equals(reversed)) {
                return true;
            }
            if (condition.isAnd()) {
                Collections.addAll(required, condition.getArgs());
            }
        }
        return false;
    }

    private SeqExpr<CharSort> string(Expression raw) {
        consumeStep();
        Expression expr = Nodes.unwrap(raw);
        if (expr instanceof NameExpr n && strings.containsKey(n.getNameAsString())) {
            return strings.get(n.getNameAsString());
        }
        if (expr instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
            return concat(string(b.getLeft()), string(b.getRight()));
        }
        if (expr instanceof MethodCallExpr c && c.getScope().isPresent()) {
            SeqExpr<CharSort> text = string(c.getScope().get());
            if (c.getNameAsString().equals("concat") && c.getArguments().size() == 1) {
                return concat(text, string(c.getArgument(0)));
            }
            if (c.getNameAsString().equals("substring")
                    && (c.getArguments().size() == 1 || c.getArguments().size() == 2)) {
                contentsRequired = true;
                IntExpr start = z.mkBV2Int(integer(c.getArgument(0)), true);
                IntExpr end =
                        c.getArguments().size() == 2 ? z.mkBV2Int(integer(c.getArgument(1)), true) : z.mkLength(text);
                path.add(z.mkAnd(z.mkGe(start, z.mkInt(0)), z.mkGe(end, start), z.mkLe(end, z.mkLength(text))));
                return z.mkExtract(text, start, z.mkSub(end, start));
            }
        }
        if (expr instanceof StringLiteralExpr s && s.asString().chars().allMatch(c -> c >= 32 && c < 127 && c != 92)) {
            return z.mkString(s.asString());
        }
        throw new Unsupported();
    }

    private BitVecExpr length(SeqExpr<CharSort> text) {
        return lengths.computeIfAbsent(text, k -> z.mkInt2BV(32, z.mkLength(k)));
    }

    private SeqExpr<CharSort> concat(SeqExpr<CharSort> a, SeqExpr<CharSort> b) {
        contentsRequired = true;
        SeqExpr<CharSort> result = z.mkConcat(a, b);
        lengths.put(result, z.mkBVAdd(length(a), length(b)));
        path.add(z.mkLe(z.mkLength(result), z.mkInt(Integer.MAX_VALUE)));
        return result;
    }

    // Поддерживаем только один ASCII-диапазон. Ограничиваем число разворачиваемых повторов.
    private BoolExpr matches(SeqExpr<CharSort> text, Expression pattern) {
        if (!pattern.isStringLiteralExpr()) {
            throw new Unsupported();
        }
        String p = pattern.asStringLiteralExpr().asString().replace("\\d", "[0-9]");
        if (p.length() < 5 || !Set.of("[0-9]", "[a-z]", "[A-Z]").contains(p.substring(0, 5))) {
            throw new Unsupported();
        }
        ReExpr<SeqSort<CharSort>> atom = z.mkRange(z.mkString(p.substring(1, 2)), z.mkString(p.substring(3, 4)));
        String repeat = p.substring(5);
        if (repeat.isEmpty()) {
            return z.mkInRe(text, atom);
        }
        if (repeat.equals("*")) {
            return z.mkInRe(text, z.mkStar(atom));
        }
        if (repeat.equals("+")) {
            return z.mkInRe(text, z.mkPlus(atom));
        }
        if (!repeat.matches("\\{[1-9][0-9]?(,[1-9][0-9]?)?}")) {
            throw new Unsupported();
        }
        String[] counts = repeat.substring(1, repeat.length() - 1).split(",");
        int lo = Integer.parseInt(counts[0]), hi = Integer.parseInt(counts[counts.length - 1]);
        if (hi > 32 || lo > hi) {
            throw new Unsupported();
        }
        return z.mkInRe(text, z.mkLoop(atom, lo, hi));
    }

    private FPExpr fp(Expression raw) {
        consumeStep();
        Expression expr = Nodes.unwrap(raw);
        if (expr instanceof NameExpr n && floats.containsKey(n.getNameAsString())) {
            return floats.get(n.getNameAsString());
        }
        if (expr instanceof DoubleLiteralExpr literal) {
            String text = literal.getValue().replace("_", "");
            return text.endsWith("f") || text.endsWith("F")
                    ? z.mkFP(Float.parseFloat(text), z.mkFPSort32())
                    : z.mkFP(Double.parseDouble(text), z.mkFPSort64());
        }
        if (expr instanceof BinaryExpr b) {
            FPExpr a = fp(b.getLeft());
            FPExpr c = fp(b.getRight());
            if (!a.getSort().equals(c.getSort())) {
                throw new Unsupported();
            }
            FPRMExpr round = z.mkFPRoundNearestTiesToEven();
            return switch (b.getOperator()) {
                case PLUS -> z.mkFPAdd(round, a, c);
                case MINUS -> z.mkFPSub(round, a, c);
                case MULTIPLY -> z.mkFPMul(round, a, c);
                case DIVIDE -> z.mkFPDiv(round, a, c);
                default -> throw new Unsupported();
            };
        }
        throw new Unsupported();
    }

    private BoolExpr condition(Expression raw) {
        consumeStep();
        Expression e = Nodes.unwrap(raw);
        if (e instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return z.mkNot(condition(u.getExpression()));
        }
        if (e instanceof MethodCallExpr c && c.getScope().isPresent()) {
            Expression scope = c.getScope().get();
            String method = c.getNameAsString();
            if (method.equals("containsKey")
                    && collection(c) != null
                    && c.getArguments().size() == 1) {
                return contains(collection(c), key(collection(c), c.getArgument(0)));
            }
            if (method.equals("matches") && c.getArguments().size() == 1) {
                contentsRequired = true;
                return matches(string(scope), c.getArgument(0));
            }
            if (method.equals("isEmpty") && c.getArguments().isEmpty()) {
                return z.mkEq(length(string(scope)), bv(0));
            }
            if (c.getArguments().size() != 1) {
                throw new Unsupported();
            }
            if (Set.of("Double", "Float", "java.lang.Double", "java.lang.Float").contains(scope.toString())) {
                FPExpr value = fp(c.getArgument(0));
                return switch (method) {
                    case "isFinite" -> z.mkNot(z.mkOr(z.mkFPIsNaN(value), z.mkFPIsInfinite(value)));
                    case "isNaN" -> z.mkFPIsNaN(value);
                    case "isInfinite" -> z.mkFPIsInfinite(value);
                    default -> throw new Unsupported();
                };
            }
            contentsRequired = true;
            SeqExpr<CharSort> owner = string(scope);
            SeqExpr<CharSort> arg = string(c.getArgument(0));
            return switch (method) {
                case "equals" -> z.mkAnd(z.mkEq(owner, arg), z.mkEq(length(owner), length(arg)));
                case "startsWith" -> z.mkAnd(z.mkPrefixOf(arg, owner), z.mkBVUGE(length(owner), length(arg)));
                case "endsWith" -> z.mkAnd(z.mkSuffixOf(arg, owner), z.mkBVUGE(length(owner), length(arg)));
                case "contains" -> z.mkAnd(z.mkContains(owner, arg), z.mkBVUGE(length(owner), length(arg)));
                default -> throw new Unsupported();
            };
        }
        if (!(e instanceof BinaryExpr b)) {
            throw new Unsupported();
        }
        if (b.getOperator() == BinaryExpr.Operator.AND || b.getOperator() == BinaryExpr.Operator.OR) {
            boolean and = b.getOperator() == BinaryExpr.Operator.AND;
            BoolExpr left = condition(b.getLeft());
            int begin = path.size();
            BoolExpr right = condition(b.getRight());
            for (int i = begin; i < path.size(); i++) {
                path.set(i, z.mkImplies(and ? left : z.mkNot(left), path.get(i)));
            }
            return and ? z.mkAnd(left, right) : z.mkOr(left, right);
        }
        if (!arrays.isEmpty() && (b.getOperator() == BinaryExpr.Operator.EQUALS
                || b.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            Expression left = Nodes.unwrap(b.getLeft());
            Expression right = Nodes.unwrap(b.getRight());
            if (left instanceof NameExpr a && arrays.containsKey(a.getNameAsString())
                    || right instanceof NameExpr c && arrays.containsKey(c.getNameAsString())) {
                BitVecExpr first = left.isNullLiteralExpr() ? bv(0) : reference(left).identity;
                BitVecExpr second = right.isNullLiteralExpr() ? bv(0) : reference(right).identity;
                BoolExpr same = z.mkEq(first, second);
                return b.getOperator() == BinaryExpr.Operator.EQUALS ? same : z.mkNot(same);
            }
        }
        if (b.findFirst(ArrayAccessExpr.class).isPresent()) {
            throw new Unsupported();
        }
        BitVecExpr l = integer(b.getLeft());
        BitVecExpr r = integer(b.getRight());
        return switch (b.getOperator()) {
            case EQUALS -> z.mkEq(l, r);
            case NOT_EQUALS -> z.mkNot(z.mkEq(l, r));
            case LESS -> z.mkBVSLT(l, r);
            case LESS_EQUALS -> z.mkBVSLE(l, r);
            case GREATER -> z.mkBVSGT(l, r);
            case GREATER_EQUALS -> z.mkBVSGE(l, r);
            default -> throw new Unsupported();
        };
    }
}
