package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.privacy.DiagnosticSinks.Output;
import ru.akvine.zond.rules.support.privacy.DiagnosticSinks.Sink;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Proof;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** Правила диагностики совместно обходят места вывода. Тексты сообщений в индекс не копируются. */
public final class DiagnosticIndex {
    public enum Group {
        SECRET, PERSONAL, EXCEPTION, AUTHORIZATION
    }

    public record Finding(SourceFile source, Node site, Group group, Sink sink, Proof proof, String otherPlace,
                          boolean authorizationOnly) {
        public Finding(SourceFile source, Node site, Group group, Sink sink, Proof proof, String otherPlace) {
            this(source, site, group, sink, proof, otherPlace, false);
        }
    }

    private static final PerSources<DiagnosticIndex> CACHE = new PerSources<>();
    private final List<Finding> findings;

    public static List<Finding> of(List<SourceFile> sources) {
        return CACHE.get(sources, DiagnosticIndex::new).findings;
    }

    public static List<Finding> of(ScanContext context) {
        return context.indexes().module(DiagnosticIndex.class,
                () -> new DiagnosticIndex(context.sources(), context.configFiles())).findings;
    }

    public DiagnosticIndex(List<SourceFile> sources) {
        this(sources, List.of());
    }

    public DiagnosticIndex(List<SourceFile> sources, List<ConfigFile> settings) {
        ProtectedProperties properties = ProtectedProperties.of(sources);
        DiagnosticPaths paths = new DiagnosticPaths(sources);
        DiagnosticBindings bindings = new DiagnosticBindings(settings);
        RenderedTypes rendered = new RenderedTypes(properties, paths, bindings);
        DiagnosticCallers callers = new DiagnosticCallers(sources);
        SecretReads reads = new SecretReads(sources);
        List<Finding> result = new ArrayList<>();
        for (SourceFile source : sources) {
            List<Finding> file = analyze(source, properties, reads, rendered, paths, callers, bindings);
            file.sort(Comparator.comparingInt(finding -> finding.site().getBegin().map(pos -> pos.line).orElse(0)));
            result.addAll(file);
        }
        findings = List.copyOf(result);
    }

    public static List<Finding> analyze(SourceFile source, ProtectedProperties properties, SecretReads reads,
                                        RenderedTypes rendered, DiagnosticPaths paths, DiagnosticCallers callers,
                                        DiagnosticBindings bindings) {
        List<Finding> result = new ArrayList<>();
        DiagnosticFlow flow = new DiagnosticFlow(properties, rendered, paths, bindings);
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            Output output = DiagnosticSinks.of(call).orElse(null);
            if (output == null || output.fields().isEmpty() || unreachable(call)) {
                continue;
            }
            DiagnosticFlow.Assessment assessment = flow.assess(output.fields());
            PrivateValue exposure = assessment.value();
            add(result, source, call, output.sink(), exposure);
            if (exposure.secret() == null && output.sink() == Sink.LOGGER) {
                Optional<String> other = reads.otherUse(output.fields());
                if (other.isPresent()) {
                    Proof proof = PrivateValue.credential(Origin.OTHER_USE, Confidence.SUSPICION).secret();
                    result.add(new Finding(source, call, Group.SECRET, output.sink(), proof, other.get()));
                    exposure = exposure.or(new PrivateValue(proof, null, false));
                }
            }
            if (assessment.dependsOnArguments()) {
                callers.inspect(call, output.sink(), output.fields(), flow, result, exposure);
            }
        }
        for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
            PrivateValue value = DiagnosticSinks.exception(creation, flow);
            if (value.disclosed() && !unreachable(creation)) {
                add(result, source, creation, Sink.EXCEPTION, value);
            } else if (!value.disclosed() && DiagnosticSinks.standardMessage(creation) && !unreachable(creation)) {
                List<LogBindings.Field> message = List.of(new LogBindings.Field("", creation.getArgument(0)));
                if (flow.assess(message).dependsOnArguments()) {
                    callers.inspect(creation, Sink.EXCEPTION, message, flow, result, value);
                }
            }
        }
        return result;
    }

    public static boolean unreachable(Node site) {
        return Nodes.enclosingCallable(site).filter(owner -> ConstantValues.isUnreachable(site, owner)).isPresent();
    }

    public static void add(List<Finding> result, SourceFile source, Node site, Sink sink, PrivateValue value) {
        if (sink == Sink.EXCEPTION) {
            if (value.disclosed()) {
                Proof proof = value.secret() != null ? value.secret() : value.personal();
                result.add(new Finding(source, site, Group.EXCEPTION, sink, proof, ""));
            }
            return;
        }
        if (sink == Sink.LOGGER && value.authorization() != null) {
            result.add(new Finding(source, site, Group.AUTHORIZATION, sink, value.authorization(), ""));
        }
        if (value.secret() != null) {
            result.add(new Finding(source, site, Group.SECRET, sink, value.secret(), "",
                    sink == Sink.LOGGER && value.credential() == null && value.authorization() != null));
        }
        if (value.personal() != null) {
            result.add(new Finding(source, site, Group.PERSONAL, sink, value.personal(), ""));
        }
    }
}
