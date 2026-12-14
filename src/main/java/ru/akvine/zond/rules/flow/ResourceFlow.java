package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.TryStmt;
import java.util.Map;
import java.util.Set;

/** Переходы по методам Java API. Само состояние разделяется между ссылками в HeapState. */
public final class ResourceFlow {
    private static final Set<String> CLOSED_CHECK = Set.of(
            "Connection", "Statement", "PreparedStatement", "CallableStatement", "ResultSet",
            "Socket", "ServerSocket", "DatagramSocket");
    private static final Set<String> OPEN_CHECK = Set.of(
            "Channel", "ReadableByteChannel", "WritableByteChannel", "SeekableByteChannel", "FileChannel",
            "SocketChannel", "AsynchronousFileChannel", "AsynchronousSocketChannel", "ServerSocketChannel",
            "DatagramChannel");

    private final Map<String, String> declaredTypes;

    public ResourceFlow(Map<String, String> declaredTypes) {
        this.declaredTypes = declaredTypes;
    }

    public void closeResources(TryStmt statement, FlowState state) {
        if (state == null) {
            return;
        }
        for (int i = statement.getResources().size() - 1; i >= 0; i--) {
            Expression resource = statement.getResources().get(i);
            if (resource instanceof VariableDeclarationExpr declaration) {
                for (VariableDeclarator variable : declaration.getVariables()) {
                    String name = variable.getNameAsString();
                    state.heap.closeResource(name, declaredTypes.get(name), resource);
                }
            } else {
                String name = FlowInterpreter.heapName(resource, state);
                if (name != null) {
                    state.heap.closeResource(name, declaredTypes.get(name), resource);
                }
            }
        }
    }

    public static boolean checksStatus(MethodCallExpr call) {
        return call.getArguments().isEmpty() && call.getScope().isPresent()
                && (call.getNameAsString().equals("isOpen") || call.getNameAsString().equals("isClosed"));
    }

    public void refine(MethodCallExpr call, FlowState whenTrue, FlowState whenFalse) {
        if (!checksStatus(call)) {
            return;
        }
        String name = FlowInterpreter.heapName(call.getScope().orElseThrow(), whenTrue);
        if (name == null) {
            return;
        }
        String type = declaredTypes.get(name);
        boolean closed = call.getNameAsString().equals("isClosed");
        if (type == null || !(closed ? CLOSED_CHECK : OPEN_CHECK).contains(type)) {
            return;
        }
        FlowState closedState = closed ? whenTrue : whenFalse;
        FlowState openState = closed ? whenFalse : whenTrue;
        closedState.heap.assumeClosed(name, type, call);
        openState.heap.reopenResource(name);
    }

    public ResourceLifecycle.Closure observe(MethodCallExpr call, FlowState state, boolean reportUses) {
        boolean close = call.getNameAsString().equals("close") && call.getArguments().isEmpty();
        if (call.getScope().isEmpty() || !close && !state.heap.hasClosedResources()) {
            return null;
        }
        boolean reopen = ResourceLifecycle.reopened(call.getNameAsString());
        if (!close && !reopen && (!reportUses || !ResourceLifecycle.requiresOpen(call))) {
            return null;
        }
        String name = FlowInterpreter.heapName(call.getScope().orElseThrow(), state);
        if (name == null) {
            return null;
        }
        if (close) {
            state.heap.closeResource(name, declaredTypes.get(name), call);
        } else if (reopen) {
            state.heap.reopenResource(name);
        } else {
            return state.heap.firstUseAfterClose(name);
        }
        return null;
    }
}
