package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallGraph.Invocation;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LogBindings.Field;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.DiagnosticIndex.Finding;
import ru.akvine.zond.rules.support.privacy.DiagnosticSinks.Sink;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Подставляет аргументы обёрток логирования. Разные вызывающие методы не делят состояние. */
public final class DiagnosticCallers {
    private static final int MAX_CALLS = 72;
    private static final int MAX_DEPTH = 4;
    private final Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
    private final Map<MethodDeclaration, List<Invocation>> sites = new IdentityHashMap<>();
    private final Map<Node, Map<Sink, PrivateValue>> reported = new IdentityHashMap<>();
    private final List<SourceFile> sources;
    private CallGraph.Invocations incoming;

    public DiagnosticCallers(List<SourceFile> sources) {
        this.sources = sources;
        for (SourceFile source : sources) {
            files.put(source.unit(), source);
        }
    }

    public List<Invocation> calls(MethodDeclaration target) {
        if (incoming == null) {
            incoming = CallGraph.invocations(sources);
        }
        return sites.computeIfAbsent(target, incoming::uniqueCallsTo);
    }

    public void inspect(Node sink, Sink kind, List<Field> fields, DiagnosticFlow flow, List<Finding> result,
                        PrivateValue known) {
        if (!(Nodes.enclosingCallable(sink).orElse(null) instanceof MethodDeclaration owner)
                || owner.getParameters().isEmpty() || ExecutionSources.test(sink)) {
            return;
        }
        new Search(sink, kind, fields, flow, result).visit(owner, known);
    }

    public final class Search {
        private final Node sink;
        private final Sink kind;
        private final List<Field> fields;
        private final DiagnosticFlow flow;
        private final List<Finding> result;
        private final List<Invocation> chain = new ArrayList<>();
        private int remaining = MAX_CALLS;

        public Search(Node sink, Sink kind, List<Field> fields, DiagnosticFlow flow, List<Finding> result) {
            this.sink = sink;
            this.kind = kind;
            this.fields = fields;
            this.flow = flow;
            this.result = result;
        }

        public void visit(MethodDeclaration target, PrivateValue known) {
            if (chain.size() >= MAX_DEPTH || remaining <= 0 || target.getParameters().isEmpty()
                    || known.credential() != null && known.personal() != null && known.authorization() != null
                    || kind == Sink.EXCEPTION && known.disclosed()) {
                return;
            }
            for (Invocation call : calls(target)) {
                if (--remaining < 0) {
                    break;
                }
                if (call.caller() == target || chain.stream().anyMatch(edge -> edge.target() == call.caller())) {
                    continue;
                }
                SourceFile source = call.site().findCompilationUnit().map(files::get).orElse(null);
                if (source == null || ExecutionSources.test(source)) {
                    continue;
                }
                chain.add(call);
                DiagnosticFlow.Assessment replay = flow.replay(sink, fields, chain);
                PrivateValue additional = replay.value().additionalTo(known);
                if (additional.disclosed()) {
                    Map<Sink, PrivateValue> seen = reported.computeIfAbsent(call.site(), ignored -> new EnumMap<>(Sink.class));
                    PrivateValue old = seen.getOrDefault(kind, PrivateValue.UNKNOWN);
                    PrivateValue fresh = additional.additionalTo(old);
                    if (fresh.disclosed() && (kind != Sink.EXCEPTION || !old.disclosed())) {
                        seen.put(kind, old.or(fresh));
                        DiagnosticIndex.add(result, source, call.site(), kind, fresh);
                    }
                }
                if (replay.dependsOnArguments() && call.caller() instanceof MethodDeclaration caller) {
                    visit(caller, known.or(additional));
                }
                chain.removeLast();
            }
        }
    }
}
