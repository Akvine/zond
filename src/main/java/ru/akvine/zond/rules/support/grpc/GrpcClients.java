package ru.akvine.zond.rules.support.grpc;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Инспектируем реальные вызовы нового blocking stub. Внедрённому клиенту не приписываем чужие настройки. */
public final class GrpcClients {
    public enum Kind {
        UNUSED, EXPIRED, RETAINED, UNTIMED
    }

    private static final String[] OPTIONS = GrpcTypes.CONFIGURATION.toArray(String[]::new);
    private static final Set<String> STUB_METHODS = Set.of(
            "getChannel", "getCallOptions", "toString", "equals", "hashCode", "getClass", "build");
    private static final PerSources<GrpcClients> INDEX = new PerSources<>();
    private final Map<Kind, List<MethodCallExpr>> findings = new EnumMap<>(Kind.class);

    private GrpcClients(Review scan) {
        scan.calls(OPTIONS).filter(GrpcTypes::configured).filter(GrpcClients::active)
                .forEach(this::inspectSetting);
        Set<MethodDeclaration> methods = Collections.newSetFromMap(new IdentityHashMap<>());
        scan.calls("newBlockingStub", "newBlockingV2Stub").filter(GrpcTypes::factory)
                .flatMap(call -> Evidence.method(call).stream()).filter(methods::add)
                .filter(method -> !TestClasses.isInside(method)).forEach(this::inspectRequests);
    }

    public static void inspect(Review scan, Kind kind) {
        GrpcClients analysis = INDEX.get(scan.context().sources(), sources -> new GrpcClients(scan));
        String message = switch (kind) {
            case UNUSED -> "Настройки gRPC неизменяемы. Сохраните возвращённый экземпляр или сразу выполните вызов на нём";
            case EXPIRED -> "К моменту начала вызова срок уже истекает. Проверьте длительность и единицу времени";
            case RETAINED -> "Абсолютный deadline вычисляется при настройке. При повторном использовании клиента "
                    + "бюджет уже уменьшился или истёк. Задавайте срок при каждом вызове";
            case UNTIMED -> "Вызов на новом blocking stub не задаёт deadline. Проверьте внешний контекст, "
                    + "перехватчик и настройки сервиса, иначе ожидание может оказаться неограниченным";
        };
        for (MethodCallExpr call : analysis.findings.getOrDefault(kind, List.of())) {
            scan.reportAt(call.getName(), message);
        }
    }

    private static boolean active(MethodCallExpr site) {
        return !TestClasses.isInside(site)
                && Evidence.method(site).filter(method -> ConstantValues.isUnreachable(site, method)).isEmpty();
    }

    private void inspectSetting(MethodCallExpr call) {
        if (Evidence.discarded(call)) {
            add(Kind.UNUSED, call);
        } else if (GrpcDeadlines.expired(call)) {
            add(Kind.EXPIRED, call);
        } else if (GrpcDeadlines.retained(call)) {
            add(Kind.RETAINED, call);
        }
    }

    private void inspectRequests(MethodDeclaration method) {
        if (method.getBody().isEmpty() || incomingRpc(method)) {
            return;
        }
        List<MethodCallExpr> calls = method.getBody().get().findAll(MethodCallExpr.class);
        Set<MethodCallExpr> dropped = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr call : calls) {
            if (Evidence.named(call, "withDeadline", "withDeadlineAfter") && Evidence.discarded(call) && active(call)) {
                call.getScope().map(GrpcClients::untimedClient).ifPresent(dropped::add);
            }
        }
        for (MethodCallExpr call : calls) {
            if (call.getScope().isEmpty() || GrpcTypes.CONFIGURATION.contains(call.getNameAsString())
                    || STUB_METHODS.contains(call.getNameAsString()) || call.getArguments().isEmpty()) {
                continue;
            }
            MethodCallExpr stub = untimedClient(call.getScope().get());
            if (stub != null && !dropped.contains(stub) && active(call)) {
                add(Kind.UNTIMED, call);
            }
        }
    }

    private static boolean incomingRpc(MethodDeclaration method) {
        return method.getParameters().stream().anyMatch(GrpcTypes::observer)
                || Messaging.ownerOf(method).filter(owner -> owner.getExtendedTypes().stream()
                        .anyMatch(type -> type.getNameAsString().endsWith("ImplBase"))).isPresent();
    }

    private static MethodCallExpr untimedClient(Expression receiver) {
        Expression current = receiver;
        for (int step = 0; step < 32; step++) {
            current = LocalTypes.initialExpression(current);
            if (!(current instanceof MethodCallExpr call)) {
                return null;
            }
            if (GrpcTypes.factory(call) && Evidence.named(call, "newBlockingStub", "newBlockingV2Stub")) {
                return configuredChannel(call.getArgument(0)) ? null : call;
            }
            if (call.getScope().isEmpty() || !GrpcTypes.CONFIGURATION.contains(call.getNameAsString())
                    || Evidence.named(call, "withDeadlineAfter", "withInterceptors", "withChannel")
                    || Evidence.named(call, "withDeadline") && !cleared(call)) {
                return null;
            }
            current = call.getScope().get();
        }
        return null;
    }

    private static boolean cleared(MethodCallExpr call) {
        return call.getArguments().size() == 1 && Nodes.unwrap(call.getArgument(0)).isNullLiteralExpr();
    }

    private static boolean configuredChannel(Expression value) {
        Expression channel = LocalTypes.initialExpression(value);
        return channel.findFirst(MethodCallExpr.class, setup ->
                Evidence.named(setup, "intercept", "interceptForward", "defaultServiceConfig")).isPresent();
    }

    private void add(Kind kind, MethodCallExpr call) {
        findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(call);
    }
}
