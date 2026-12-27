package ru.akvine.zond.rules.support.grpc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodIR;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.protobuf.ProtoDocument;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Трассировка протокола StreamObserver на графе метода с независимым состоянием для каждого получателя. */
public final class GrpcObservers {
    public enum Kind {
        AFTER_END, MULTIPLE, UNFINISHED
    }

    public record Progress(int value, int terminal) {
        private static final Progress OPEN = new Progress(-1, -1);

        public boolean unfinished() {
            return value >= 0 && terminal < 0;
        }
    }

    public record Finding(MethodCallExpr site, MethodCallExpr earlier, String reason) {
        public void report(Review scan) {
            if (scan.explainPaths() && earlier != null) {
                scan.report(site.getName(), reason, List.of(
                        scan.step(earlier.getName(), "Первый вызов " + earlier.getNameAsString(), 0),
                        scan.step(site.getName(), "Следующий вызов на том же StreamObserver", 0)));
            } else {
                scan.reportAt(site.getName(), reason);
            }
        }
    }

    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);

    private GrpcObservers(Review scan) {
        Set<MethodDeclaration> methods = Collections.newSetFromMap(new IdentityHashMap<>());
        scan.calls("onNext", "onCompleted", "onError")
                .flatMap(call -> Evidence.method(call).stream())
                .filter(methods::add)
                .filter(method -> method.getBody().isPresent() && !TestClasses.isInside(method))
                .forEach(method -> method.getParameters().stream().filter(GrpcTypes::observer)
                        .filter(observer -> !ConstantValues.isReassigned(observer))
                        .forEach(observer -> inspect(scan, method, observer)));
    }

    public static void inspect(Review scan, Kind kind) {
        GrpcObservers index = scan.context().indexes().module(GrpcObservers.class, () -> new GrpcObservers(scan));
        for (Finding finding : index.findings.getOrDefault(kind, List.of())) {
            finding.report(scan);
        }
    }

    private void inspect(Review scan, MethodDeclaration method, Parameter observer) {
        BlockStmt body = method.getBody().orElseThrow();
        List<MethodCallExpr> events = body.findAll(MethodCallExpr.class, call -> signal(call)
                && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == observer
                && !Nodes.isInNestedScope(call, body) && !ConstantValues.isUnreachable(call, body));
        if (events.isEmpty()) {
            return;
        }
        Optional<ProtoDocument.Rpc> rpc = GrpcContracts.of(scan.context()).response(method, observer);
        Flow flow = new Flow(events, rpc.isPresent() && !rpc.get().streamOutput());
        Optional<Set<Progress>> exits = MethodIR.of(body).propagate(Progress.OPEN, flow::step,
                (test, fact, truth) -> ConstantValues.condition(test).map(value -> value == truth).orElse(true));
        if (exits.isEmpty()) {
            return;
        }
        flow.results.forEach((kind, items) -> findings.computeIfAbsent(kind, key -> new ArrayList<>()).addAll(items));
        if (rpc.isPresent() && !escapes(body, observer)) {
            exits.get().stream().filter(Progress::unfinished).mapToInt(Progress::value).min().ifPresent(index ->
                    findings.computeIfAbsent(Kind.UNFINISHED, key -> new ArrayList<>()).add(new Finding(
                            events.get(index), null, "У RPC " + rpc.get().method()
                            + " есть выход после onNext без onCompleted или onError. Проверьте завершение ответа")));
        }
    }

    private boolean signal(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "onCompleted" -> call.getArguments().isEmpty();
            case "onNext", "onError" -> call.getArguments().size() == 1;
            default -> false;
        };
    }

    private boolean escapes(BlockStmt body, Parameter observer) {
        for (NameExpr name : body.findAll(NameExpr.class)) {
            if (LocalTypes.aliasRoot(name).orElse(null) != observer) {
                continue;
            }
            if (Nodes.isInNestedScope(name, body)) {
                return true;
            }
            Node parent = name.getParentNode().orElse(null);
            if (parent instanceof MethodCallExpr call && call.getScope().orElse(null) == name
                    || parent instanceof VariableDeclarator variable && variable.getInitializer().orElse(null) == name) {
                continue;
            }
            return true;
        }
        return false;
    }

    public static final class Flow {
        private final List<MethodCallExpr> events;
        private final Map<MethodCallExpr, Integer> positions = new IdentityHashMap<>();
        private final Set<MethodCallExpr> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<Kind, List<Finding>> results = new EnumMap<>(Kind.class);
        private final boolean singleResponse;

        public Flow(List<MethodCallExpr> events, boolean singleResponse) {
            this.events = events;
            this.singleResponse = singleResponse;
            for (int index = 0; index < events.size(); index++) {
                positions.put(events.get(index), index);
            }
        }

        public Set<Progress> step(MethodIR.Instruction instruction, Progress before) {
            if (instruction.node() instanceof ThrowStmt) {
                return Set.of();
            }
            Progress state = before;
            for (MethodCallExpr call : instruction.calls()) {
                Integer index = positions.get(call);
                if (index == null) {
                    continue;
                }
                if (state.terminal() >= 0) {
                    add(Kind.AFTER_END, call, state.terminal(),
                            "После onError или onCompleted запрещено отправлять новые сигналы этому получателю");
                } else if (Evidence.named(call, "onNext")) {
                    if (singleResponse && state.value() >= 0) {
                        add(Kind.MULTIPLE, call, state.value(),
                                "Схема RPC допускает один ответ. Несколько onNext разрешены для потокового ответа");
                    }
                    state = new Progress(index, -1);
                } else {
                    state = new Progress(state.value(), index);
                }
            }
            return Set.of(state);
        }

        private void add(Kind kind, MethodCallExpr call, int previous, String reason) {
            if (events.get(previous) != call && reported.add(call)) {
                results.computeIfAbsent(kind, key -> new ArrayList<>()).add(
                        new Finding(call, events.get(previous), reason));
            }
        }
    }
}
