package ru.akvine.zond.rules.support.io;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class BufferAccess {
    private static final Set<String> TYPES = Set.of("ByteBuffer", "CharBuffer", "IntBuffer", "LongBuffer",
            "ShortBuffer", "DoubleBuffer", "FloatBuffer", "MappedByteBuffer");
    private static final Set<String> WRITES = Set.of("put", "putInt", "putLong", "putShort", "putChar", "putFloat", "putDouble");
    private static final Set<String> READS = Set.of("get", "getInt", "getLong", "getShort", "getChar", "getFloat", "getDouble");
    private static final Set<String> REPOSITION = Set.of("flip", "clear", "rewind", "reset", "compact", "position");
    private static final Set<String> VIEWS = Set.of("duplicate", "slice", "alignedSlice", "asIntBuffer", "asCharBuffer",
            "asLongBuffer", "asShortBuffer", "asFloatBuffer", "asDoubleBuffer");
    private static final String[] SOURCES = {"put", "putInt", "putLong", "putShort", "putChar", "putFloat",
            "putDouble", "read"};

    private BufferAccess() {
    }

    public static void array(Review scan) {
        if (!ProjectWords.hasAny(scan.context().sources(), TYPES)) {
            return;
        }
        scan.calls("array", "arrayOffset").filter(call -> call.getArguments().isEmpty() && call.getScope().isPresent())
                .filter(call -> !TestClasses.isInside(call)).forEach(call ->
                        Evidence.method(call).filter(method -> !ConstantValues.isUnreachable(call, method))
                                .ifPresent(method -> array(scan, method, call)));
    }

    private static void array(Review scan, MethodDeclaration method, MethodCallExpr call) {
        ValueOrigins values = new ValueOrigins(method);
        Expression buffer = call.getScope().orElseThrow();
        String kind = inaccessible(buffer, values);
        if (kind == null || Guards.guardedByBranch(call, (check, truth) -> truth
                && check instanceof MethodCallExpr test && Evidence.named(test, "hasArray")
                && test.getScope().filter(scope -> values.same(scope, buffer)).isPresent())) {
            return;
        }
        scan.report(call, kind + ". Проверьте hasArray() или скопируйте данные через get в отдельный массив");
    }

    private static String inaccessible(Expression value, ValueOrigins values) {
        Expression current = values.source(value);
        for (int step = 0; step < 14 && current instanceof MethodCallExpr call; step++) {
            if (Evidence.named(call, "allocateDirect") && IoTypes.bufferFactory(call)) {
                return "Прямой буфер не гарантирует доступ к массиву";
            }
            Expression scope = call.getScope().orElse(null);
            if (scope == null) {
                return null;
            }
            if (Evidence.named(call, "asReadOnlyBuffer") && (IoTypes.buffer(scope)
                    || values.source(scope) instanceof MethodCallExpr source && IoTypes.bufferFactory(source))) {
                return "Для буфера только для чтения доступ к массиву запрещён";
            }
            String name = call.getNameAsString();
            if (!VIEWS.contains(name) && !WRITES.contains(name) && !REPOSITION.contains(name)
                    && !Evidence.named(call, "limit", "mark", "order", "asReadOnlyBuffer")) {
                return null;
            }
            current = values.source(scope);
        }
        return null;
    }

    public static void transitions(Review scan) {
        if (!ProjectWords.hasAny(scan.context().sources(), TYPES)) {
            return;
        }
        Set<MethodDeclaration> methods = Collections.newSetFromMap(new IdentityHashMap<>());
        scan.calls(SOURCES).filter(BufferAccess::fills).map(Evidence::method).flatMap(Optional::stream)
                .filter(methods::add).filter(method -> !TestClasses.isInside(method))
                .forEach(method -> transitions(scan, method));
    }

    private static boolean fills(MethodCallExpr call) {
        if (Evidence.named(call, "read")) {
            return call.getArguments().size() == 1 && IoTypes.channel(call);
        }
        return relativePut(call) && call.getScope().filter(BufferAccess::buffer).isPresent();
    }

    private static boolean buffer(Expression value) {
        if (IoTypes.buffer(value)) {
            return true;
        }
        Expression current = LocalTypes.initialExpression(value);
        return current instanceof MethodCallExpr source && IoTypes.bufferFactory(source);
    }

    private static void transitions(Review scan, MethodDeclaration method) {
        List<MethodCallExpr> calls = new ArrayList<>(method.findAll(MethodCallExpr.class));
        calls.removeIf(call -> call.getEnd().isEmpty() || Nodes.isInNestedScope(call, method) || ConstantValues.isUnreachable(call, method));
        calls.sort(Comparator.comparing(call -> call.getEnd().orElseThrow()));
        ValueOrigins values = new ValueOrigins(method);
        List<Fill> active = new ArrayList<>();
        for (MethodCallExpr call : calls) {
            if (fills(call)) {
                Expression buffer = Evidence.named(call, "read") ? call.getArgument(0) : call.getScope().orElseThrow();
                active.add(new Fill(root(buffer, values), call));
            } else if (!active.isEmpty()) {
                consume(scan, values, active, call);
            }
        }
    }

    public record Fill(Expression buffer, MethodCallExpr write) {
    }

    private static void consume(Review scan, ValueOrigins values, List<Fill> active, MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        boolean channel = Evidence.named(call, "write") && !call.getArguments().isEmpty() && IoTypes.channel(call);
        if (channel || relativeGet(call)) {
            Expression used = channel ? call.getArgument(0) : scope;
            if (used != null) {
                Expression buffer = root(used, values);
                if (active.removeIf(fill -> values.same(fill.buffer(), buffer)
                        && !Branches.areExclusive(fill.write(), call))) {
                    scan.report(call, "После заполнения позиция буфера находится за записанными данными. "
                            + "Перед последовательным чтением установите позицию и предел, например через flip()");
                }
            }
        }
        if (scope != null && REPOSITION.contains(call.getNameAsString())
                && (!Evidence.named(call, "position") || !call.getArguments().isEmpty())) {
            Expression buffer = root(scope, values);
            active.removeIf(fill -> values.same(fill.buffer(), buffer) && !Branches.areExclusive(fill.write(), call));
        }
        if (!call.getArguments().isEmpty()) {
            active.removeIf(fill -> call.getArguments().stream().anyMatch(arg -> values.same(fill.buffer(), arg))
                    && !Branches.areExclusive(fill.write(), call));
        }
    }

    private static Expression root(Expression expression, ValueOrigins values) {
        Expression current = values.source(expression);
        for (int step = 0; step < 12 && current instanceof MethodCallExpr call
                && call.getScope().isPresent() && (WRITES.contains(call.getNameAsString())
                || REPOSITION.contains(call.getNameAsString()) || Evidence.named(call, "limit", "mark", "order")); step++) {
            current = values.source(call.getScope().orElseThrow());
        }
        return current;
    }

    private static boolean relativePut(MethodCallExpr call) {
        int arguments = call.getArguments().size();
        return WRITES.contains(call.getNameAsString()) && (arguments == 1 || arguments == 3);
    }

    private static boolean relativeGet(MethodCallExpr call) {
        if (!READS.contains(call.getNameAsString())) {
            return false;
        }
        int arguments = call.getArguments().size();
        return arguments == 0 || arguments == 3 || arguments == 1
                && (call.getArgument(0).isArrayCreationExpr()
                || LocalTypes.typeOf(call.getArgument(0)).orElse("").endsWith("[]"));
    }
}
