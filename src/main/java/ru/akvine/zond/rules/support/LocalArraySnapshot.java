package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.flow.ArrayContents;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/** Содержимое локального массива перед чтением. Неизвестная запись или передача наружу отменяет вывод. */
public final class LocalArraySnapshot {
    private static final int MAX_STATEMENTS = 128;
    private static final int MAX_REFERENCES = 512;

    private final Set<Node> aliases = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> names = new HashSet<>();
    private final List<Expression> cells;
    private final Expression read;
    private final Expression observation;
    private final ArraySources sources;
    private final int depth;

    public LocalArraySnapshot(List<Expression> cells, Expression read, Expression observation,
                              ArraySources sources, int depth) {
        this.cells = cells;
        this.read = read;
        this.observation = observation;
        this.sources = sources;
        this.depth = depth;
    }

    public static List<Expression> read(Expression input, Expression initial, List<Expression> cells,
                                        Expression observation, Expression callback, ArraySources sources, int depth) {
        Expression read = Nodes.unwrap(input);
        if (initial == read || Nodes.isInside(read, observation) && LocalTypes.isolatedInitializer(initial, read)) {
            return cells.contains(null) ? null : cells;
        }
        if (!read.isNameExpr()) {
            return null;
        }
        Node site = ValueOrigins.parent(initial);
        Node root;
        if (site instanceof VariableDeclarator variable && !ConstantValues.isReassigned(variable)) {
            root = variable;
        } else if (site instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && Nodes.unwrap(assignment.getTarget()).isNameExpr()) {
            root = LocalTypes.findDeclaration(assignment.getTarget()).orElse(null);
            if (!(root instanceof Parameter || root instanceof VariableDeclarator)) {
                return null;
            }
        } else {
            return null;
        }
        ExpressionStmt declaration = site.findAncestor(ExpressionStmt.class).orElse(null);
        if (declaration == null || !(declaration.getParentNode().orElse(null) instanceof BlockStmt block)
                || !Nodes.isInside(read, block) || Nodes.isInNestedScope(read, block)
                || !Nodes.isInside(observation, block) || Nodes.isInNestedScope(observation, block)) {
            return null;
        }
        LocalArraySnapshot snapshot = new LocalArraySnapshot(cells, read, observation, sources, depth);
        snapshot.bind(root);
        return snapshot.replay(block, declaration, callback) && !cells.contains(null) ? cells : null;
    }

    public static List<Expression> initialContents(Expression initial, ArrayInitializerExpr array) {
        if (array != null) {
            return array.getValues().size() > FactoryInputs.LIMIT ? null : new ArrayList<>(array.getValues());
        }
        if (!(initial instanceof ArrayCreationExpr creation) || creation.getLevels().size() != 1) {
            return null;
        }
        Long size = creation.getLevels().get(0).getDimension().map(ConstantOperations::number).orElse(null);
        if (size == null || size < 0 || size > FactoryInputs.LIMIT) {
            return null;
        }
        Expression empty = creation.getElementType().isPrimitiveType() ? null : new NullLiteralExpr();
        return new ArrayList<>(Collections.nCopies(size.intValue(), empty));
    }

    public static List<Expression> parameter(Parameter parameter, Expression read, List<Expression> contents,
                                             Expression observation, ArraySources sources, int depth) {
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration owner)
                || owner.getBody().isEmpty()) {
            return null;
        }
        BlockStmt body = owner.getBody().get();
        if (!Nodes.isInside(observation, body) || Nodes.isInNestedScope(observation, body)) {
            return null;
        }
        List<Expression> copy = new ArrayList<>(contents);
        LocalArraySnapshot snapshot = new LocalArraySnapshot(copy, read, observation, sources, depth);
        snapshot.bind(parameter);
        return snapshot.replay(body, null, null) && !copy.contains(null) ? copy : null;
    }

    public void bind(Node local) {
        if (local instanceof VariableDeclarator variable) {
            names.add(variable.getNameAsString());
        } else if (local instanceof Parameter parameter) {
            names.add(parameter.getNameAsString());
        } else {
            return;
        }
        aliases.add(local);
    }

    public boolean alias(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        return current instanceof NameExpr name && names.contains(name.getNameAsString())
                && aliases.contains(LocalTypes.findDeclaration(name).orElse(null));
    }

    public boolean replay(BlockStmt block, Statement declaration, Expression callback) {
        int start = declaration == null ? 0 : block.getStatements().indexOf(declaration);
        int references = 0;
        for (int i = start; i >= 0 && i < block.getStatements().size() && i - start <= MAX_STATEMENTS; i++) {
            Statement statement = block.getStatement(i);
            boolean consumer = Nodes.isInside(observation, statement);
            for (NameExpr use : statement.findAll(NameExpr.class)) {
                if (use == read || !alias(use) || statement == declaration && initializes(use)
                        || ConstantValues.isUnreachable(use, block, sources.condition)
                        || callback != null && Nodes.isInside(use, callback)) {
                    continue;
                }
                if (++references > MAX_REFERENCES || Nodes.isInNestedScope(use, block)
                        || !consume(use, consumer, block)) {
                    return false;
                }
            }
            if (consumer) {
                return alias(read);
            }
        }
        return false;
    }

    public static boolean initializes(NameExpr use) {
        return use.getParentNode().orElse(null) instanceof AssignExpr assignment && assignment.getTarget() == use;
    }

    public boolean consume(NameExpr use, boolean consumer, BlockStmt block) {
        Node parent = ValueOrigins.parent(use);
        while (parent instanceof CastExpr cast && cast.getType().isReferenceType()) {
            parent = ValueOrigins.parent(cast);
        }
        if (parent instanceof FieldAccessExpr field && field.getNameAsString().equals("length")) {
            return true;
        }
        if (parent instanceof VariableDeclarator local && !ConstantValues.isReassigned(local)) {
            bind(local);
            return true;
        }
        if (parent instanceof AssignExpr assignment && consumer && assignment.getTarget() == use) {
            // При a = new Object[]{a[1], a[0]} справа ещё доступен исходный массив.
            return Nodes.isInside(read, assignment.getValue());
        }
        if (parent instanceof ArrayAccessExpr access) {
            Node operation = ValueOrigins.parent(access);
            if (operation instanceof AssignExpr assignment && Nodes.unwrap(assignment.getTarget()) == access) {
                if (consumer) {
                    return Nodes.isInside(read, assignment.getValue());
                }
                if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                    return false;
                }
                if (!executesOnce(assignment, block, sources.condition)) {
                    return ArrayLoopFill.apply(access, assignment, block, cells, this::alias);
                }
                int position = index(access.getIndex());
                if (position < 0 || position >= cells.size()) {
                    return false;
                }
                cells.set(position, source(assignment.getValue()));
                return true;
            }
            return !(operation instanceof UnaryExpr update && ReachingDefinitions.isUpdate(update));
        }
        if (consumer || !(parent instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getNameAsString().equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")
                && call.getArguments().size() == 1 && ValueOrigins.parent(call) instanceof MethodCallExpr operation
                && operation.getNameAsString().equals("reverse") && LibrarySymbols.on(operation, "java.util.Collections")
                && executesOnce(operation, block, sources.condition)) {
            if (ArrayContents.spreads(call, FactoryInputs.declaredType(call.getArgument(0)))) {
                Collections.reverse(cells);
            }
            return true;
        }
        if (Loggers.isLogCall(call) && Loggers.isSlf4j(call)) {
            return true;
        }
        if (!executesOnce(call, block, sources.condition)) {
            return false;
        }
        if (call.getNameAsString().equals("fill") && LibrarySymbols.on(call, "java.util.Arrays")) {
            return fill(call);
        }
        if (call.getNameAsString().equals("arraycopy") && LibrarySymbols.on(call, "java.lang.System")) {
            return copy(call, use);
        }
        return false;
    }

    public static boolean executesOnce(Expression write, BlockStmt block) {
        return executesOnce(write, block, ConstantValues::condition);
    }

    public static boolean executesOnce(Expression write, BlockStmt block,
                                       Function<Expression, Optional<Boolean>> condition) {
        if (!(ValueOrigins.parent(write) instanceof ExpressionStmt statement)) {
            return false;
        }
        for (Node node = statement.getParentNode().orElse(null); node != block; node = node.getParentNode().orElse(null)) {
            if (!(node instanceof BlockStmt) && !(node instanceof IfStmt branch
                    && condition.apply(branch.getCondition()).isPresent())) {
                return false;
            }
        }
        return true;
    }

    public Expression source(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        if (current instanceof ArrayAccessExpr access && alias(access.getName())) {
            int position = index(access.getIndex());
            return position < 0 || position >= cells.size() ? null : cells.get(position);
        }
        return current;
    }

    public int index(Expression value) {
        return index(value, cells.size(), this::alias);
    }

    public static int index(Expression value, int size, Predicate<Expression> alias) {
        Expression current = Nodes.unwrap(value);
        if (current instanceof FieldAccessExpr field && field.getNameAsString().equals("length")
                && alias.test(field.getScope())) {
            return size;
        }
        if (current instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.MINUS
                && Nodes.unwrap(binary.getLeft()) instanceof FieldAccessExpr length
                && length.getNameAsString().equals("length") && alias.test(length.getScope())) {
            Long delta = ConstantOperations.number(binary.getRight());
            return delta == null || delta < 0 || delta > size ? -1 : size - delta.intValue();
        }
        Long index = ConstantOperations.number(current);
        return index == null || index < 0 || index > size ? -1 : index.intValue();
    }

    public boolean fill(MethodCallExpr call) {
        int size = call.getArguments().size();
        if (size != 2 && size != 4 || !alias(call.getArgument(0))) {
            return false;
        }
        int start = size == 4 ? index(call.getArgument(1)) : 0;
        int end = size == 4 ? index(call.getArgument(2)) : cells.size();
        if (start < 0 || end < start || end > cells.size()) {
            return false;
        }
        Collections.fill(cells.subList(start, end), source(call.getArgument(size - 1)));
        return true;
    }

    public boolean copy(MethodCallExpr call, NameExpr use) {
        if (call.getArguments().size() != 5) {
            return false;
        }
        boolean same = alias(call.getArgument(0));
        if (!alias(call.getArgument(2)) || same && Nodes.unwrap(call.getArgument(0)) != use) {
            return same;
        }
        List<Expression> from = cells;
        if (!same) {
            FactoryInputs source = sources.read(call.getArgument(0), null, call, null, depth + 1);
            if (source == null) {
                return false;
            }
            from = source.values();
        }
        int start = ArraySources.position(call.getArgument(1), call.getArgument(0), from.size());
        int destination = index(call.getArgument(3));
        int count = index(call.getArgument(4));
        if (start < 0 || destination < 0 || count < 0 || start + count > from.size()
                || destination + count > cells.size()) {
            return false;
        }
        List<Expression> snapshot = new ArrayList<>(from.subList(start, start + count));
        Collections.copy(cells.subList(destination, destination + count), snapshot);
        return true;
    }
}
