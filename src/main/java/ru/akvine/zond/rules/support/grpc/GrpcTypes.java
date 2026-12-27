package ru.akvine.zond.rules.support.grpc;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Принимаем инфраструктурные типы gRPC и вложенные типы, создаваемые protoc-gen-grpc-java. */
public final class GrpcTypes {
    private static final String OPTIONS = "io.grpc.CallOptions";
    private static final String DEADLINE = "io.grpc.Deadline";
    private static final Set<String> STUB_BASES = Set.of(
            "AbstractStub", "AbstractAsyncStub", "AbstractBlockingStub", "AbstractFutureStub");
    private static final Set<String> OBSERVERS = Set.of(
            "StreamObserver", "ServerCallStreamObserver", "CallStreamObserver", "ClientCallStreamObserver");
    public static final Set<String> FACTORIES = Set.of(
            "newBlockingStub", "newBlockingV2Stub", "newStub", "newFutureStub");
    public static final Set<String> CONFIGURATION = Set.of(
            "withDeadline", "withDeadlineAfter", "withWaitForReady", "withoutWaitForReady", "withExecutor",
            "withOption", "withChannel", "withInterceptors", "withCompression", "withCallCredentials",
            "withMaxInboundMessageSize", "withMaxOutboundMessageSize", "withOnReadyThreshold",
            "withAuthority", "withStreamTracerFactory");

    private GrpcTypes() {
    }

    public static boolean observer(Parameter parameter) {
        String name = LocalTypes.typeName(parameter.getType());
        return OBSERVERS.contains(name) && LibraryTypes.isType(parameter.getType(), "io.grpc.stub." + name);
    }

    public static boolean configured(MethodCallExpr method) {
        return CONFIGURATION.contains(method.getNameAsString()) && method.getScope().filter(GrpcTypes::stubOrOptions).isPresent();
    }

    public static boolean stubOrOptions(Expression expression) {
        Expression current = expression;
        for (int step = 0; step < 32; step++) {
            current = Nodes.unwrap(current);
            if (current instanceof MethodCallExpr call) {
                if (factory(call)) {
                    return true;
                }
                if (!CONFIGURATION.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                    return false;
                }
                current = call.getScope().get();
                continue;
            }
            if (current instanceof FieldAccessExpr access && access.getNameAsString().equals("DEFAULT")
                    && owner(access.getScope(), OPTIONS)) {
                return true;
            }
            if (LibraryTypes.declared(current).filter(GrpcTypes::clientType).isPresent()) {
                return true;
            }
            Expression initial = LocalTypes.initialExpression(current);
            if (initial == current) {
                break;
            }
            current = initial;
        }
        return false;
    }

    public static boolean clientType(Type type) {
        String name = LocalTypes.typeName(type);
        if (name.equals("CallOptions")) {
            return LibraryTypes.isType(type, OPTIONS);
        }
        if (STUB_BASES.contains(name)) {
            return LibraryTypes.isType(type, "io.grpc.stub." + name);
        }
        if (!type.isClassOrInterfaceType() || !name.endsWith("Stub")) {
            return false;
        }
        String written = type.asClassOrInterfaceType().getNameWithScope();
        if (generated(written, name)) {
            return true;
        }
        return type.findCompilationUnit().filter(unit -> unit.getImports().stream()
                .anyMatch(item -> !item.isAsterisk() && generated(item.getNameAsString(), name))).isPresent();
    }

    private static boolean generated(String qualified, String name) {
        int split = qualified.lastIndexOf('.');
        if (split < 0 || !qualified.substring(split + 1).equals(name)) {
            return false;
        }
        String outer = qualified.substring(0, split);
        String owner = outer.substring(outer.lastIndexOf('.') + 1);
        if (!owner.endsWith("Grpc")) {
            return false;
        }
        String service = owner.substring(0, owner.length() - 4);
        return name.equals(service + "BlockingStub") || name.equals(service + "BlockingV2Stub")
                || name.equals(service + "Stub") || name.equals(service + "FutureStub");
    }

    public static boolean factory(MethodCallExpr call) {
        return FACTORIES.contains(call.getNameAsString()) && call.getArguments().size() == 1
                && call.getScope().filter(scope -> scope.isNameExpr() || scope.isFieldAccessExpr())
                .map(Object::toString).filter(scope -> scope.endsWith("Grpc")).isPresent();
    }

    public static boolean relativeDeadline(MethodCallExpr call) {
        return Evidence.named(call, "after") && call.getArguments().size() == 2
                && call.getScope().filter(scope -> owner(scope, DEADLINE)).isPresent();
    }

    public static boolean owner(Expression value, String type) {
        String name = type.substring(type.lastIndexOf('.') + 1);
        return value.isNameExpr() && value.asNameExpr().getNameAsString().equals(name)
                && LibraryTypes.imported(value, type, name)
                || value.isFieldAccessExpr() && value.toString().equals(type);
    }
}
