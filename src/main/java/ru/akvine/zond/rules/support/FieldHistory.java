package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Значение поля с учётом владельца, локальных ссылок и безусловных записей в вызванном методе. */
public final class FieldHistory {
    private static final Set<String> OPTIONAL_READS = Set.of("isPresent", "isEmpty", "get", "getAsInt", "getAsLong",
            "getAsDouble", "orElse");
    private static final int MAX_DEPTH = 5;
    private static final int MAX_CALLS = 64;
    private int remaining;
    private final CreatedFields created = new CreatedFields();
    private final Map<Node, List<Expression>> actions = new IdentityHashMap<>();

    public record Stored(Expression value, CallFrame frame) {
        public static final Stored UNKNOWN = new Stored(null, null);
    }

    public record Location(VariableDeclarator field, Node object, FieldDeclaration declaration) {
        public static Location of(Expression value) {
            VariableDeclarator member = value instanceof FieldAccessExpr access
                    ? ConcreteReceiver.field(access).orElse(null)
                    : LocalTypes.findDeclaration(value).filter(VariableDeclarator.class::isInstance)
                    .map(VariableDeclarator.class::cast).orElse(null);
            if (member == null || !(member.getParentNode().orElse(null) instanceof FieldDeclaration declaration)) {
                return null;
            }
            Node object = declaration.getParentNode().orElse(null);
            if (!declaration.isStatic() && value instanceof FieldAccessExpr access && !access.getScope().isThisExpr()) {
                object = ElementHistory.stableRoot(access.getScope());
            }
            return object != null ? new Location(member, object, declaration) : null;
        }

        public Location inCaller(MethodCallExpr site, CallFrame frame) {
            if (declaration.isStatic()) {
                return this;
            }
            Expression actual;
            if (implicit()) {
                actual = site.getScope().orElse(null);
                if (actual == null || actual.isThisExpr()) {
                    return this;
                }
            } else if (object instanceof Parameter parameter) {
                actual = frame.argument(parameter);
            } else {
                return null;
            }
            Node receiver = actual == null ? null : ElementHistory.stableRoot(actual);
            return receiver == null ? null : new Location(field, receiver, declaration);
        }

        public boolean same(Location other) {
            return other != null && other.field == field && other.object == object;
        }

        public boolean implicit() {
            return declaration.getParentNode().orElse(null) == object;
        }

        public boolean sensitiveToCall(MethodCallExpr call) {
            Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
            if (receiver == null || receiver.isThisExpr() || ElementHistory.aliases(receiver, object)
                    || ElementHistory.captures(receiver, object) || ElementHistory.passed(call.getArguments(), object)) {
                return true;
            }
            if (OPTIONAL_READS.contains(call.getNameAsString()) && same(of(receiver))) {
                return false;
            }
            return declaration.isStatic() && ConcreteReceiver.owner(receiver).orElse(null) == object;
        }
    }

    public boolean sameRead(Expression tested, Expression read) {
        Location source = Location.of(tested);
        if (source == null || !source.same(Location.of(read)) || source.declaration().isVolatile()) {
            return false;
        }
        if (source.declaration().isFinal()) {
            return true;
        }
        Node owner = Nodes.enclosingCallable(read).orElse(null);
        return owner != null && Nodes.isInside(tested, owner) && !Nodes.isInNestedScope(read, owner)
                && Evidence.before(tested, read) && previous(source, owner, tested, read, new CallFrame(read), 0) == null;
    }

    public CreatedFields created() {
        return created;
    }

    public Stored finalValue(Location slot, Expression read, CallFrame frame) {
        if (slot.field().getInitializer().isPresent()) {
            return new Stored(slot.field().getInitializer().get(), frame);
        }
        if (slot.declaration().isStatic()
                || !(slot.declaration().getParentNode().orElse(null) instanceof TypeDeclaration<?> type)) {
            return Stored.UNKNOWN;
        }
        Expression scope = read instanceof FieldAccessExpr access ? access.getScope() : null;
        if ((scope == null || scope.isThisExpr()) && frame.call() instanceof MethodCallExpr call && frame.outer() != null) {
            scope = call.getScope().orElse(null);
            frame = frame.outer();
        }
        if (scope == null) {
            return Stored.UNKNOWN;
        }
        return new Stored(created.argument(scope, type, slot.field().getNameAsString(), frame), frame);
    }

    public Stored written(Expression read, CallFrame frame) {
        Location slot = Location.of(read);
        if (slot == null) {
            return Stored.UNKNOWN;
        }
        if (slot.declaration().isFinal()) {
            return finalValue(slot, read, frame);
        }
        if (slot.declaration().isVolatile() && !uniformWrites(slot)) {
            return Stored.UNKNOWN;
        }
        Node usage = read;
        for (int step = 0; step < MAX_DEPTH; step++) {
            Node owner = Nodes.enclosingCallable(usage).orElse(null);
            if (owner == null || Nodes.isInNestedScope(usage, owner)) {
                return Stored.UNKNOWN;
            }
            Stored value = previous(slot, owner, null, usage, frame, 0);
            if (value != null) {
                return value;
            }
            if (!(frame.call() instanceof MethodCallExpr call) || frame.method() != owner || frame.outer() == null) {
                break;
            }
            slot = slot.inCaller(call, frame);
            if (slot == null) {
                break;
            }
            usage = call;
            frame = frame.outer();
        }
        return Stored.UNKNOWN;
    }

    public static boolean uniformWrites(Location slot) {
        Expression initial = slot.field().getInitializer().orElse(null);
        if (!slot.declaration().isPrivate() || initial == null || !(slot.object() instanceof TypeDeclaration<?> owner)) {
            return false;
        }
        return owner.findFirst(AssignExpr.class, assignment -> slot.same(Location.of(assignment.getTarget()))
                && !initial.equals(assignment.getValue())).isEmpty();
    }

    /** null означает отсутствие записи, UNKNOWN означает возможную запись неизвестного значения. */
    public Stored previous(Location slot, Node owner, Node after, Node before, CallFrame frame, int depth) {
        if (depth == 0) {
            remaining = MAX_CALLS;
        }
        if (depth >= MAX_DEPTH || --remaining < 0) {
            return Stored.UNKNOWN;
        }
        List<Expression> events = actions.computeIfAbsent(owner, ElementHistory::index);
        for (int i = events.size() - 1; i >= 0; i--) {
            Expression event = events.get(i);
            if (before != null && !Evidence.before(event, before) || after != null && !Evidence.before(after, event)) {
                continue;
            }
            Stored value;
            if (event instanceof AssignExpr assignment) {
                Location changed = Location.of(assignment.getTarget());
                if (changed == null || changed.field() != slot.field()) {
                    continue;
                }
                value = slot.same(changed) && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                        ? new Stored(assignment.getValue(), frame) : Stored.UNKNOWN;
            } else if (event instanceof MethodCallExpr call && slot.sensitiveToCall(call)) {
                value = effect(slot, call, frame, depth);
            } else {
                continue;
            }
            if (value == null || !frame.facts().reachable(event, owner)) {
                continue;
            }
            if (Nodes.isInNestedScope(event, owner) || Branches.conditional(event, before, owner, true, frame.facts())) {
                return Stored.UNKNOWN;
            }
            return value;
        }
        return null;
    }

    public Stored effect(Location slot, MethodCallExpr call, CallFrame frame, int depth) {
        if (call.getScope().map(LocalTypes::initialExpression).orElse(null) instanceof LambdaExpr lambda
                && call.getNameAsString().equals("run") && call.getArguments().isEmpty()) {
            ContainerEffects action = ContainerEffects.of(lambda.getParameters(), lambda.getBody(), call.getArguments());
            if (action != null && action.operation() instanceof AssignExpr assignment
                    && slot.same(Location.of(assignment.getTarget())) && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
                return new Stored(assignment.getValue(), frame);
            }
            return Stored.UNKNOWN;
        }
        MethodDeclaration method = CallFrame.target(call);
        if (method == null || remaining <= 0) {
            return Stored.UNKNOWN;
        }
        CallFrame nested = frame.enter(call, method);
        if (method.findFirst(ReturnStmt.class, statement -> nested.facts().reachable(statement, method)
                && Branches.conditional(statement, null, method, true, nested.facts())).isPresent()) {
            return Stored.UNKNOWN;
        }
        Node object = receiverInMethod(slot, call, method);
        if (object == null) {
            return Stored.UNKNOWN;
        }
        Location inside = new Location(slot.field(), object, slot.declaration());
        return previous(inside, method, null, null, nested, depth + 1);
    }

    /** Переносим объект в тело метода только при однозначном совпадении получателя или параметра. */
    public static Node receiverInMethod(Location slot, MethodCallExpr call, MethodDeclaration method) {
        Node declaringType = slot.declaration().getParentNode().orElseThrow();
        if (slot.declaration().isStatic()) {
            return declaringType;
        }
        Expression scope = call.getScope().orElse(null);
        boolean same = slot.implicit() ? scope == null || scope.isThisExpr()
                : scope != null && ElementHistory.aliases(scope, slot.object());
        Node object = same && !method.isStatic() && method.getParentNode().orElse(null) == declaringType
                ? declaringType : null;
        for (int i = 0; i < call.getArguments().size(); i++) {
            Expression actual = call.getArgument(i);
            if (ElementHistory.aliases(actual, slot.object()) || slot.implicit() && actual.isThisExpr()) {
                Parameter parameter = method.getParameter(i);
                if (object != null || ConstantValues.isReassigned(parameter)) {
                    return null;
                }
                object = parameter;
            }
        }
        return object;
    }
}
