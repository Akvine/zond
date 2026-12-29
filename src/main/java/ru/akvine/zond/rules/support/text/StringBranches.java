package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.BranchConditions;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** Варианты строкового значения в точке чтения. Неизвестная ветвь всегда остаётся среди вариантов. */
public final class StringBranches {
    private static final int MAX_DEPTH = 16;
    private static final int MAX_EXPRESSIONS = 96;
    private static final int MAX_RETURNS = 16;
    private int remaining = MAX_EXPRESSIONS;
    private final BranchConditions conditions = new BranchConditions();
    private final List<Value> choices = new ArrayList<>();
    private boolean incomplete;

    public record Value(Expression origin, String text, BranchConditions.Path path) {
        public Value(Expression origin, String text) {
            this(origin, text, BranchConditions.Path.ANY);
        }

        public Value(Expression origin) {
            this(origin, origin.isStringLiteralExpr() ? origin.asStringLiteralExpr().asString()
                    : origin.isTextBlockLiteralExpr() ? origin.asTextBlockLiteralExpr().asString() : null);
        }

        public boolean absent() {
            return origin.isNullLiteralExpr();
        }

        @Override
        public String toString() {
            return "Value[absent=" + absent() + ", known=" + (text != null) + "]";
        }
    }

    public record Alternatives(List<Value> values, boolean incomplete, boolean filtered) {
        public Alternatives {
            values = List.copyOf(values);
        }
    }

    private StringBranches() {
    }

    public static Alternatives possible(Expression input) {
        return possible(input, new CallFrame(input));
    }

    public static Alternatives possible(Expression input, CallFrame frame) {
        return possible(input, frame, null);
    }

    public static Alternatives possible(Expression input, CallFrame frame, Predicate<ArgumentFacts> accepted) {
        StringBranches branches = new StringBranches();
        branches.collect(input, frame, 0);
        CallFrame caller = frame.outer() == null ? frame : frame.outer();
        boolean filtered = branches.choices.removeIf(value -> branches.conditions.excluded(input, frame, value.path())
                || accepted != null && value.path() != BranchConditions.Path.ANY
                && !accepted.test(branches.conditions.facts(caller, value.path())));
        return new Alternatives(branches.choices, branches.incomplete || branches.choices.isEmpty(), filtered);
    }

    public void collect(Expression input, CallFrame frame, int depth) {
        if (depth >= MAX_DEPTH || --remaining < 0) {
            incomplete = true;
            return;
        }
        Expression value = Nodes.unwrap(input);
        if (value.isCastExpr() && value.asCastExpr().getType().isReferenceType()) {
            collect(value.asCastExpr().getExpression(), frame, depth + 1);
        } else if (value instanceof ConditionalExpr choice) {
            Optional<Boolean> known = frame.facts().condition(choice.getCondition());
            if (known.isPresent()) {
                collect(known.get() ? choice.getThenExpr() : choice.getElseExpr(), frame, depth + 1);
            } else {
                branch(choice.getThenExpr(), frame, depth + 1, conditions.assume(choice.getCondition(), true, frame));
                branch(choice.getElseExpr(), frame, depth + 1, conditions.assume(choice.getCondition(), false, frame));
            }
        } else if (value instanceof SwitchExpr selection) {
            List<Expression> results = SwitchValues.results(selection, frame.facts());
            incomplete |= results.isEmpty();
            for (Expression result : results) {
                for (BranchConditions.Path path : conditions.selections(selection, result, frame)) {
                    branch(result, frame, depth + 1, path);
                }
            }
        } else if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            concatenate(binary, binary.getLeft(), binary.getRight(), frame, depth);
        } else if (value instanceof ArrayAccessExpr access) {
            Expression cell = StringElements.element(access, frame.facts());
            if (cell != null) {
                collect(cell, frame, depth + 1);
            } else if (!indexed(access, frame, depth)) {
                choices.add(new Value(value));
            }
        } else if (value.isNameExpr() || value.isFieldAccessExpr()) {
            int start = choices.size();
            read(value, frame, depth);
            refineNull(value, start);
        } else if (value instanceof MethodCallExpr call) {
            call(call, frame, depth);
        } else {
            choices.add(new Value(value));
        }
    }

    public void branch(Expression value, CallFrame frame, int depth, BranchConditions.Path required) {
        if (required == null) {
            return;
        }
        int start = choices.size();
        collect(value, frame, depth);
        restrict(start, required);
    }

    public void restrict(int start, BranchConditions.Path required) {
        if (required == BranchConditions.Path.ANY) {
            return;
        }
        for (int i = choices.size() - 1; i >= start; i--) {
            Value candidate = choices.get(i);
            BranchConditions.Path merged = candidate.path().merge(required);
            if (merged == null) {
                choices.remove(i);
            } else {
                choices.set(i, new Value(candidate.origin(), candidate.text(), merged));
            }
        }
    }

    public boolean indexed(Expression access, CallFrame frame, int depth) {
        StringElements.Cells cells = StringElements.cells(access);
        if (cells == null || !(LocalTypes.initialExpression(cells.index()) instanceof ConditionalExpr choice)) {
            return false;
        }
        for (boolean truth : List.of(true, false)) {
            Expression index = truth ? choice.getThenExpr() : choice.getElseExpr();
            Expression selected = cells.selected(index, frame.facts());
            if (selected == null) {
                incomplete = true;
            } else {
                branch(selected, frame, depth + 1, conditions.assume(choice.getCondition(), truth, frame));
            }
        }
        return true;
    }

    public void call(MethodCallExpr call, CallFrame frame, int depth) {
        StringDefaults defaults = StringDefaults.of(call);
        if (defaults != null) {
            defaults(defaults, frame, depth);
            return;
        }
        Expression element = StringElements.element(call, frame.facts());
        if (element != null) {
            collect(element, frame, depth + 1);
            return;
        }
        if (call.getNameAsString().equals("get") && indexed(call, frame, depth)) {
            return;
        }
        StringTemplate template = StringTemplate.of(call, frame.facts());
        if (template != null) {
            render(call, template, frame, depth);
            return;
        }
        Expression receiver = call.getScope().orElse(null);
        if (receiver != null && call.getArguments().isEmpty() && transformsText(call)) {
            transform(call, receiver, frame, depth);
            return;
        }
        if (receiver != null && call.getNameAsString().equals("concat") && call.getArguments().size() == 1
                && !Types.isDeclaredInProject(call) && LibraryTypes.compatible(receiver, "String", "java.lang.String")) {
            concatenate(call, receiver, call.getArgument(0), frame, depth);
            return;
        }
        if (receiver != null && call.getNameAsString().equals("get") && call.getArguments().isEmpty()
                && LibraryTypes.isType(receiver, "java.util.function.Supplier")) {
            supply(receiver, frame, depth + 1);
            return;
        }
        MethodDeclaration target = boundMethod(call);
        if (target == null) {
            choices.add(new Value(call));
        } else {
            returns(frame.enter(call, target), depth);
        }
    }

    public void read(Expression value, CallFrame frame, int depth) {
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared instanceof Parameter parameter && frame.outer() != null) {
            Expression actual = frame.argument(parameter);
            if (actual != null) {
                if (!ConstantValues.isReassigned(parameter)) {
                    collect(actual, frame.outer(), depth + 1);
                    return;
                }
                Expression replacement = StringDefaults.parameterFallback(parameter, value);
                if (replacement != null) {
                    int start = choices.size();
                    collect(actual, frame.outer(), depth + 1);
                    if (choices.subList(start, choices.size()).removeIf(Value::absent)) {
                        collect(replacement, frame, depth + 1);
                    }
                    return;
                }
            }
        }
        List<Expression> sources = frame.definitions().alternatives(value);
        if (sources.isEmpty()) {
            choices.add(new Value(value));
            return;
        }
        for (Expression source : sources) {
            int start = choices.size();
            BranchConditions.Path required = sources.size() > 1
                    ? conditions.assignment(source, value, declared, frame) : BranchConditions.Path.ANY;
            branch(source, frame, depth + 1, required);
            if (sources.size() > 1 && value.isNameExpr() && StringDefaults.replacedNull(value, declared, source)) {
                choices.subList(start, choices.size()).removeIf(Value::absent);
            }
        }
    }

    public static boolean transformsText(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "strip", "trim", "stripLeading", "stripTrailing", "toString" -> !Types.isDeclaredInProject(call);
            default -> false;
        };
    }

    public void transform(MethodCallExpr call, Expression receiver, CallFrame frame, int depth) {
        List<Value> values = take(receiver, frame, depth);
        for (Value value : values) {
            if (value.text() == null) {
                incomplete = true;
                continue;
            }
            String text = switch (call.getNameAsString()) {
                case "trim" -> value.text().trim();
                case "strip" -> value.text().strip();
                case "stripLeading" -> value.text().stripLeading();
                case "stripTrailing" -> value.text().stripTrailing();
                default -> value.text();
            };
            choices.add(new Value(call, text, value.path()));
        }
    }

    public List<Value> take(Expression input, CallFrame frame, int depth) {
        int start = choices.size();
        collect(input, frame, depth + 1);
        List<Value> result = List.copyOf(choices.subList(start, choices.size()));
        choices.subList(start, choices.size()).clear();
        return result;
    }

    public void concatenate(Expression expression, Expression first, Expression second, CallFrame frame, int depth) {
        List<Value> left = take(first, frame, depth);
        List<Value> right = take(second, frame, depth);
        choices.addAll(combine(expression, left, right));
    }

    public void render(MethodCallExpr call, StringTemplate template, CallFrame frame, int depth) {
        List<Value> text = List.of(new Value(call, ""));
        for (StringTemplate.Part part : template.parts()) {
            List<Value> suffix = part.argument() < 0 ? List.of(new Value(call, part.literal()))
                    : take(template.arguments().get(part.argument()), frame, depth);
            text = combine(call, text, suffix);
            if (text.isEmpty()) {
                return;
            }
        }
        choices.addAll(text);
    }

    public List<Value> combine(Expression expression, List<Value> left, List<Value> right) {
        List<Value> result = new ArrayList<>();
        for (Value a : left) {
            for (Value b : right) {
                if (--remaining < 0) {
                    incomplete = true;
                    return result;
                }
                BranchConditions.Path path = a.path().merge(b.path());
                if (path == null) {
                    continue;
                }
                if (a.text() == null || b.text() == null || a.text().length() + b.text().length() > 512) {
                    incomplete = true;
                    continue;
                }
                result.add(new Value(expression, a.text() + b.text(), path));
            }
        }
        return result;
    }

    public void defaults(StringDefaults defaults, CallFrame frame, int depth) {
        List<BranchConditions.Path> fallbacks = new ArrayList<>();
        if (defaults.primary() == null) {
            fallbacks.add(BranchConditions.Path.ANY);
        } else {
            for (Value value : take(defaults.primary(), frame, depth)) {
                if (value.absent()) {
                    fallbacks.add(value.path());
                } else {
                    choices.add(value);
                }
            }
        }
        if (defaults.primaryRequired()) {
            return;
        }
        for (BranchConditions.Path path : fallbacks) {
            int first = choices.size();
            if (defaults.lazy()) {
                supply(defaults.fallback(), frame, depth + 1);
            } else {
                collect(defaults.fallback(), frame, depth + 1);
            }
            restrict(first, path);
            if (defaults.resultRequired()) {
                choices.subList(first, choices.size()).removeIf(Value::absent);
            }
        }
    }

    public void supply(Expression input, CallFrame frame, int depth) {
        Expression value = LocalTypes.initialExpression(input);
        if (value instanceof LambdaExpr lambda && lambda.getParameters().isEmpty()) {
            if (lambda.getExpressionBody().isPresent()) {
                collect(lambda.getExpressionBody().orElseThrow(), frame, depth + 1);
                return;
            }
            if (lambda.getBody() instanceof BlockStmt) {
                returns(lambda, frame, depth);
                return;
            }
        } else if (value instanceof MethodReferenceExpr reference) {
            MethodDeclaration method = StringDefaults.supplier(reference);
            if (method != null) {
                returns(new CallFrame(new ArgumentFacts(), new LocalDefinitions(method), null, method, null), depth);
                return;
            }
        }
        incomplete = true;
    }

    public void returns(CallFrame frame, int depth) {
        returns(frame.method(), frame, depth);
    }

    public void returns(Node method, CallFrame frame, int depth) {
        List<ReturnStmt> results = method.findAll(ReturnStmt.class);
        if (results.size() > MAX_RETURNS) {
            incomplete = true;
            return;
        }
        boolean found = false;
        for (ReturnStmt result : results) {
            if (result.getExpression().isPresent() && !Nodes.isInNestedScope(result, method)
                    && frame.facts().reachable(result, method)) {
                BranchConditions.Path path = conditions.returnPath(result, method, frame);
                branch(result.getExpression().orElseThrow(), frame, depth + 1, path);
                found |= path != null;
            }
        }
        incomplete |= !found;
    }

    /** Перегружаемые и переопределяемые методы не дают замкнутого множества результатов. */
    public static MethodDeclaration boundMethod(MethodCallExpr call) {
        ClassOrInterfaceDeclaration owner = call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        MethodDeclaration method;
        if (owner != null && call.getScope().map(Expression::isThisExpr).orElse(true)) {
            method = MethodCalls.findCallee(call, owner).orElse(null);
        } else {
            method = Types.declaration(call).orElse(null);
        }
        return method != null && method.getParameters().size() == call.getArguments().size()
                && fixedStringMethod(method) ? method : null;
    }

    public static boolean fixedStringMethod(MethodDeclaration method) {
        if (method.getBody().isEmpty() || !LocalTypes.typeName(method.getType()).equals("String")
                || !LibraryTypes.isType(method.getType(), "java.lang.String")) {
            return false;
        }
        return method.isPrivate() || method.isStatic() || method.isFinal()
                || method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type && type.isFinal();
    }

    public void refineNull(Expression input, int start) {
        List<Value> branch = choices.subList(start, choices.size());
        if (!input.isNameExpr() || branch.stream().noneMatch(Value::absent)) {
            return;
        }
        if (Guards.guardedByBranch(input, (test, truth) -> nullTest(test, truth, input, false))) {
            branch.removeIf(Value::absent);
        } else if (Guards.guardedByBranch(input, (test, truth) -> nullTest(test, truth, input, true))) {
            branch.removeIf(candidate -> !candidate.absent());
        }
    }

    public static boolean nullTest(Expression test, boolean truth, Expression input, boolean expectNull) {
        if (test instanceof BinaryExpr relation && (relation.getOperator() == BinaryExpr.Operator.EQUALS
                || relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            boolean equal = relation.getOperator() == BinaryExpr.Operator.EQUALS;
            if ((truth == equal) != expectNull) {
                return false;
            }
            Expression left = Nodes.unwrap(relation.getLeft());
            Expression right = Nodes.unwrap(relation.getRight());
            return left.isNullLiteralExpr() && TextValues.same(input, right)
                    || right.isNullLiteralExpr() && TextValues.same(input, left);
        }
        if (test instanceof MethodCallExpr call && call.getArguments().size() == 1
                && call.getNameAsString().equals(truth == expectNull ? "isNull" : "nonNull")
                && LibrarySymbols.on(call, "java.util.Objects")) {
            return TextValues.same(input, call.getArgument(0));
        }
        return false;
    }
}
