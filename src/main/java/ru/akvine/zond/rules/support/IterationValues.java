package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.WhileStmt;

/** Проверки достижимости по известному значению переменной и размеру обхода. */
public final class IterationValues {
    private IterationValues() {
    }

    public static boolean atMostOnce(Node loop, IterationIndex index, BinaryExpr test, boolean expected) {
        Expression left = Nodes.unwrap(test.getLeft());
        Expression right = Nodes.unwrap(test.getRight());
        if (!left.isNameExpr() && !right.isNameExpr()) {
            return false;
        }
        Expression name = left.isNameExpr() ? left : right;
        Expression limit = name == left ? right : left;
        if (loop instanceof ForEachStmt each
                && test.getOperator() == (expected ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)
                && (rangeElement(each, left, right) || rangeElement(each, right, left))) {
            return true;
        }
        Long value = fixed(loop, name);
        if (value == null) {
            return false;
        }
        ArgumentFacts facts = new ArgumentFacts();
        facts.assumeValue(LocalTypes.findDeclaration(name).orElseThrow(), value);
        if (facts.condition(test).filter(actual -> actual != expected).isPresent()) {
            return true;
        }
        return value == 0 && test.getOperator() == (expected ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)
                && limit instanceof BinaryExpr offset && offset.getOperator() == BinaryExpr.Operator.MINUS
                && IterationBounds.nonNegative(offset.getRight()) == 1 && count(loop, index, offset.getLeft());
    }

    public static boolean rangeElement(ForEachStmt loop, Expression name, Expression expected) {
        VariableDeclarator element = loop.getVariable().getVariable(0);
        if (!name.isNameExpr() || LocalTypes.findDeclaration(name).orElse(null) != element
                || !element.getTypeAsString().equals("int") && !element.getTypeAsString().equals("long")
                || ConstantValues.isReassigned(element)) {
            return false;
        }
        Node bound = LocalTypes.findDeclaration(expected).orElse(null);
        if (number(expected) == null && (bound == null || Nodes.isInside(bound, loop)
                || ConstantValues.isReassigned(bound)
                || LocalTypes.declaredType(bound).filter(type -> type.equals("int") || type.equals("long")).isEmpty())) {
            return false;
        }
        Expression current = LocalTypes.initialExpression(loop.getIterable());
        if (!(current instanceof MethodCallExpr list) || !list.getNameAsString().equals("toList")) {
            return false;
        }
        for (int step = 0; step < 10 && current instanceof MethodCallExpr call; step++) {
            if (Evidence.named(call, "range", "rangeClosed")) {
                return LibrarySymbols.on(call, "java.util.stream.IntStream")
                        || LibrarySymbols.on(call, "java.util.stream.LongStream");
            }
            if (!Evidence.named(call, "toList", "boxed", "filter", "sorted", "limit", "skip", "parallel",
                    "sequential", "unordered", "distinct", "asLongStream") || call.getScope().isEmpty()) {
                return false;
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        return false;
    }

    public static boolean count(Node loop, IterationIndex index, Expression size) {
        if (index != null && index.ascending() && index.start() >= 0
                && index.bound().equals(size) && index.stable(size)) {
            return true;
        }
        if (!(loop instanceof ForEachStmt each)
                || !(LocalTypes.initialExpression(each.getIterable()) instanceof ArrayCreationExpr array)) {
            return false;
        }
        Expression capacity = array.getLevels().getFirst().flatMap(level -> level.getDimension()).orElse(null);
        Node declaration = LocalTypes.findDeclaration(size).orElse(null);
        return capacity != null && declaration != null && LocalTypes.findDeclaration(capacity).orElse(null) == declaration
                && (declaration instanceof Parameter
                || LocalTypes.stableLocal(size).isPresent()) && !ConstantValues.isReassigned(declaration);
    }

    public static Long fixed(Node loop, Expression name) {
        if (!name.isNameExpr() || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator local)
                || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || !local.getTypeAsString().equals("int") && !local.getTypeAsString().equals("long")) {
            return null;
        }
        if (loop instanceof ForEachStmt each && each.getVariable().getVariable(0) == local
                && !ConstantValues.isReassigned(local)) {
            return uniform(each);
        }
        if (!ConstantValues.isReassigned(local)) {
            return number(name);
        }
        Statement body = loop instanceof ForStmt counter ? counter.getBody()
                : loop instanceof WhileStmt condition ? condition.getBody() : null;
        if (!(body instanceof BlockStmt block) || !Nodes.isInside(name, block)
                || block.getStatements().isEmpty() || !block.getStatement(0).isExpressionStmt()
                || !(block.getStatement(0).asExpressionStmt().getExpression() instanceof AssignExpr set)
                || set.getOperator() != AssignExpr.Operator.ASSIGN || !Evidence.before(set, name)
                || LocalTypes.findDeclaration(set.getTarget()).orElse(null) != local
                || IterationUse.onlyWrite(block, local) != set
                || block.findFirst(UnaryExpr.class, change -> IterationIndex.changes(change.getOperator())
                && LocalTypes.findDeclaration(change.getExpression()).orElse(null) == local).isPresent()) {
            return null;
        }
        return number(set.getValue());
    }

    public static Long number(Expression value) {
        return ConstantValues.evaluate(value).filter(Long.class::isInstance).map(Long.class::cast).orElse(null);
    }

    /** Проверяем ссылки до конца обхода. Передача массива неизвестному коду разрушает доказательство. */
    public static Long uniform(ForEachStmt each) {
        Expression source = Nodes.unwrap(each.getIterable());
        VariableDeclarator array = LocalTypes.stableLocal(source).orElse(null);
        if (array == null || !(array.getInitializer().orElse(null) instanceof ArrayCreationExpr initial)
                || initial.getLevels().size() != 1 || initial.getInitializer().isPresent()
                || !initial.getElementType().asString().equals("int")
                || !(each.getParentNode().orElse(null) instanceof BlockStmt block) || !Nodes.isInside(array, block)) {
            return null;
        }
        Long uniform = 0L;
        for (NameExpr use : block.findAll(NameExpr.class)) {
            if (use == source || LocalTypes.aliasRoot(use).orElse(null) != array) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof FieldAccessExpr access && access.getNameAsString().equals("length")
                    || parent instanceof VariableDeclarator alias && alias.getInitializer().orElse(null) == use
                    && alias.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                    && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (!Evidence.before(use, source)) {
                return null;
            }
            if (parent instanceof ArrayAccessExpr element && element.getName() == use && !Nodes.isInNestedScope(use, block)) {
                uniform = null;
                continue;
            }
            if (!(parent instanceof MethodCallExpr call) || !call.getNameAsString().equals("fill")
                    || call.getArguments().size() != 2 || call.getArgument(0) != use
                    || !JavaApiTypes.staticOwner(call, "java.util.Arrays")
                    || !(call.getParentNode().orElse(null) instanceof Statement write)
                    || write.getParentNode().orElse(null) != block) {
                return null;
            }
            uniform = number(call.getArgument(1));
        }
        return uniform;
    }
}
