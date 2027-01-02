package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ContainerTrace;
import ru.akvine.zond.rules.support.FieldHistory;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.OptionalTransform;
import ru.akvine.zond.rules.support.StreamPresence;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.text.StringBranches;
import ru.akvine.zond.rules.support.text.StringElements;
import ru.akvine.zond.rules.support.text.SwitchValues;

import java.util.List;
import java.util.Set;

/** Заполненность при нормальном возврате. Неизвестный результат хотя бы на одном пути сохраняет предупреждение. */
public final class OptionalResults {
    private static final int MAX_DEPTH = 14;
    private static final int MAX_CHOICES = 16;
    private static final int MAX_EXPRESSIONS = 128;
    private static final Set<String> TYPES = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");
    private static final Set<String> OPERATORS = Set.of("map", "flatMap", "filter", "or");
    private final OptionalPresence presence;
    private int remaining = MAX_EXPRESSIONS;

    public enum State {
        UNKNOWN, PRESENT, EMPTY
    }

    public record Result(State state, String text) {
        public static final Result UNKNOWN = new Result(State.UNKNOWN, null);
        public static final Result PRESENT = new Result(State.PRESENT, null);
        public static final Result EMPTY = new Result(State.EMPTY, null);

        public static Result known(String text) {
            return text == null ? PRESENT : new Result(State.PRESENT, text);
        }

        public boolean present() {
            return state == State.PRESENT;
        }

        public Result merge(Result other) {
            if (state != other.state) {
                return UNKNOWN;
            }
            if (!present() || text != null && text.equals(other.text)) {
                return this;
            }
            return PRESENT;
        }

        @Override
        public String toString() {
            return "Result[state=" + state + "]";
        }
    }

    public OptionalResults(OptionalPresence presence) {
        this.presence = presence;
    }

    public boolean present(Expression value, CallFrame frame) {
        return resolve(value, frame, 0).present();
    }

    public Result resolve(Expression input, CallFrame frame, int depth) {
        if (input == null || depth >= MAX_DEPTH || --remaining < 0) {
            return Result.UNKNOWN;
        }
        Expression value = Nodes.unwrap(input);
        if (value instanceof ConditionalExpr choice) {
            Boolean known = frame.facts().condition(choice.getCondition()).orElse(null);
            if (known != null) {
                return resolve(known ? choice.getThenExpr() : choice.getElseExpr(), frame, depth + 1);
            }
            return resolve(choice.getThenExpr(), frame, depth + 1).merge(resolve(choice.getElseExpr(), frame, depth + 1));
        }
        if (value instanceof SwitchExpr selection) {
            return alternatives(SwitchValues.results(selection, frame.facts()), frame, depth);
        }
        if (value instanceof NameExpr name) {
            return reference(name, frame, depth);
        }
        if (value.isFieldAccessExpr()) {
            return field(value, frame, depth);
        }
        if (value instanceof ArrayAccessExpr access) {
            Expression cell = ContainerTrace.element(access, frame, presence.elements());
            return resolve(cell == null ? StringElements.element(access, frame.facts()) : cell, frame, depth + 1);
        }
        if (value instanceof MethodCallExpr call) {
            return method(call, frame, depth);
        }
        return Result.UNKNOWN;
    }

    public Result field(Expression value, CallFrame frame, int depth) {
        FieldHistory.Stored stored = presence.fields().written(value, frame);
        return resolve(stored.value(), stored.frame(), depth + 1);
    }

    public Result reference(NameExpr name, CallFrame frame, int depth) {
        if (Guards.guardedByBranch(name, (test, truth) -> presence.proves(test, truth, name))) {
            return Result.PRESENT;
        }
        Node declared = LocalTypes.findDeclaration(name).orElse(null);
        if (declared != null && declared.getParentNode().orElse(null) instanceof FieldDeclaration) {
            return field(name, frame, depth);
        }
        if (declared instanceof Parameter parameter && !ConstantValues.isReassigned(parameter)) {
            return resolve(frame.argument(parameter), frame.outer(), depth + 1);
        }
        if (!(declared instanceof Parameter parameter)) {
            return alternatives(frame.definitions().alternatives(name), frame, depth);
        }
        Set<Node> writes = frame.definitions().reaching(name);
        if (writes.isEmpty() || writes.size() > MAX_CHOICES) {
            return Result.UNKNOWN;
        }
        Result combined = null;
        for (Node write : writes) {
            if (write != parameter && !LocalDefinitions.sameTarget(write, parameter)) {
                return Result.UNKNOWN;
            }
            Result next = write == parameter ? resolve(frame.argument(parameter), frame.outer(), depth + 1)
                    : resolve(LocalDefinitions.writtenValue(write), frame, depth + 1);
            combined = combined == null ? next : combined.merge(next);
        }
        return combined;
    }

    public Result alternatives(List<Expression> choices, CallFrame frame, int depth) {
        if (choices.isEmpty() || choices.size() > MAX_CHOICES) {
            return Result.UNKNOWN;
        }
        Result combined = resolve(choices.getFirst(), frame, depth + 1);
        for (int i = 1; i < choices.size() && combined != Result.UNKNOWN; i++) {
            combined = combined.merge(resolve(choices.get(i), frame, depth + 1));
        }
        return combined;
    }

    public Result method(MethodCallExpr call, CallFrame frame, int depth) {
        String name = call.getNameAsString();
        if (call.getArguments().isEmpty()) {
            if (JupiterResult.hasReason(call, frame)) {
                return Result.PRESENT;
            }
            if (name.equals("empty") && factory(call)) {
                return Result.EMPTY;
            }
            Expression component = presence.fields().created().componentValue(call, frame);
            if (component != null) {
                return resolve(component, frame, depth + 1);
            }
            if (name.equals("get") && call.getScope().isPresent()
                    && LibraryTypes.isType(call.getScope().get(), "java.util.function.Supplier")) {
                return OptionalOperators.supplied(this, LocalTypes.initialExpression(call.getScope().get()), frame, depth);
            }
            if ((name.equals("findFirst") || name.equals("findAny"))
                    && call.getScope().orElse(null) instanceof MethodCallExpr stream
                    && stream.getNameAsString().equals("stream") && stream.getArguments().isEmpty()
                    && stream.getScope().filter(OptionalResults::optional).isPresent()) {
                return resolve(stream.getScope().get(), frame, depth + 1);
            }
        }
        if (call.getArguments().size() == 1) {
            if (name.equals("of") && factory(call)) {
                Expression argument = call.getArgument(0);
                String text = frame.facts().text(argument);
                if (text == null && (argument.isConditionalExpr() || argument.isBinaryExpr())) {
                    text = frame.facts().constant(argument).filter(String.class::isInstance).map(String.class::cast).orElse(null);
                }
                return Result.known(text);
            }
            if (name.equals("ofNullable") && LibrarySymbols.on(call, "java.util.Optional")) {
                return nullable(Nodes.unwrap(call.getArgument(0)), frame, depth + 1);
            }
            if (OPERATORS.contains(name) && call.getScope().isPresent()
                    && LibraryTypes.compatible(call.getScope().get(), "Optional", "java.util.Optional")
                    && !Types.isDeclaredInProject(call)) {
                return OptionalOperators.apply(this, call, frame, depth);
            }
        }
        Expression written = ContainerTrace.element(call, frame, presence.elements());
        if (written != null) {
            return resolve(written, frame, depth + 1);
        }
        Expression element = StringElements.element(call, frame.facts());
        if (element != null) {
            return resolve(element, frame, depth + 1);
        }
        if (name.equals("get") && call.getArguments().size() == 1) {
            StringElements.Cells options = StringElements.cells(call);
            if (options != null && StringElements.index(options.index(), frame.facts()) < 0) {
                return alternatives(options.values(), frame, depth);
            }
        }
        if (StreamPresence.proven(call)) {
            return Result.PRESENT;
        }
        MethodDeclaration target = CallFrame.target(call);
        if (target == null || !returnsOptional(target)) {
            return Result.UNKNOWN;
        }
        return returns(target, frame.enter(call, target), depth);
    }

    public Result nullable(Expression value, CallFrame frame, int depth) {
        if (depth >= MAX_DEPTH || --remaining < 0) {
            return Result.UNKNOWN;
        }
        if (frame.facts().nullness(value).orElse(false)) {
            return Result.EMPTY;
        }
        if (value.isFieldAccessExpr() || LocalTypes.findDeclaration(value).flatMap(Node::getParentNode)
                .filter(FieldDeclaration.class::isInstance).isPresent()) {
            FieldHistory.Stored stored = presence.fields().written(value, frame);
            if (stored.value() != null) {
                return nullable(stored.value(), stored.frame(), depth + 1);
            }
        }
        Expression source = LocalTypes.initialExpression(value);
        if (source instanceof MethodCallExpr call && OptionalOperators.fallback(call)) {
            return OptionalOperators.unwrapped(this, call, frame, depth);
        }
        String text = frame.facts().text(value);
        if (text != null || OptionalPresence.notNull(value) || OptionalTransform.guarded(value)
                || frame.facts().nullness(value).filter(absent -> !absent).isPresent()) {
            return Result.known(text);
        }
        StringBranches.Alternatives candidates = StringBranches.possible(value, frame);
        if (candidates.incomplete() || candidates.values().isEmpty()) {
            return Result.UNKNOWN;
        }
        Result combined = null;
        for (StringBranches.Value candidate : candidates.values()) {
            if (candidate.absent() || candidate.text() == null && !OptionalPresence.notNull(candidate.origin())) {
                return Result.UNKNOWN;
            }
            Result known = Result.known(candidate.text());
            combined = combined == null ? known : combined.merge(known);
        }
        return combined;
    }

    public Result returns(MethodDeclaration target, CallFrame frame, int depth) {
        if (depth >= MAX_DEPTH || remaining <= 0) {
            return Result.UNKNOWN;
        }
        List<ReturnStmt> returns = target.findAll(ReturnStmt.class);
        if (returns.size() > MAX_CHOICES) {
            return Result.UNKNOWN;
        }
        assumeGuards(target, frame, depth);
        Result combined = null;
        for (ReturnStmt returned : returns) {
            if (Nodes.isInNestedScope(returned, target) || !frame.facts().reachable(returned, target)
                    || ConversionCatches.impossible(returned, target, frame)) {
                continue;
            }
            Result value = resolve(returned.getExpression().orElse(null), frame, depth + 1);
            combined = combined == null ? value : combined.merge(value);
            if (combined == Result.UNKNOWN) {
                return Result.UNKNOWN;
            }
        }
        return combined == null ? Result.UNKNOWN : combined;
    }

    public void assumeGuards(MethodDeclaration method, CallFrame frame, int depth) {
        for (MethodCallExpr test : method.findAll(MethodCallExpr.class)) {
            if (remaining <= 0) {
                return;
            }
            String name = test.getNameAsString();
            if (test.getScope().isEmpty() || Nodes.isInNestedScope(test, method)) {
                continue;
            }
            Expression receiver = test.getScope().get();
            if ((name.equals("isPresent") || name.equals("isEmpty")) && test.getArguments().isEmpty()
                    && optional(receiver)) {
                Result value = resolve(receiver, frame, depth + 1);
                if (value != Result.UNKNOWN) {
                    frame.facts().assume(test, name.equals("isPresent") == value.present());
                }
            } else if (OptionalOperators.fallback(test)
                    && test.getParentNode().orElse(null) instanceof VariableDeclarator local
                    && !ConstantValues.isReassigned(local)) {
                Result value = OptionalOperators.unwrapped(this, test, frame, depth + 1);
                if (value != Result.UNKNOWN) {
                    frame.facts().assumeNullness(local, !value.present());
                }
            }
        }
    }

    public static boolean optional(Expression value) {
        String type = OptionalTypes.typeOf(value).orElse("");
        return TYPES.contains(type) && LibraryTypes.compatible(value, type, "java.util." + type);
    }

    public static boolean returnsOptional(MethodDeclaration method) {
        String type = LocalTypes.typeName(method.getType());
        return TYPES.contains(type) && LibraryTypes.compatible(method.getType(), "java.util." + type);
    }

    public static boolean factory(MethodCallExpr call) {
        return LibrarySymbols.on(call, "java.util.Optional") || LibrarySymbols.on(call, "java.util.OptionalInt")
                || LibrarySymbols.on(call, "java.util.OptionalLong") || LibrarySymbols.on(call, "java.util.OptionalDouble");
    }
}
