package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Сводки коротких преобразований с однозначным получателем действуют только в текущем модуле. */
public final class TextTransforms {
    private static final PerSources<TextTransforms> CACHE = new PerSources<>();
    private final Map<SourceFile, Analysis> files = new IdentityHashMap<>();
    private final int release;
    private final List<SourceFile> sources;
    private final MembershipIterations iterations;
    private final Set<String> names = new HashSet<>();
    private final Map<MethodDeclaration, TextTransform> helpers = new IdentityHashMap<>();
    private CallGraph graph;

    public TextTransforms(List<SourceFile> sources, int targetJava) {
        this.sources = sources;
        release = targetJava;
        iterations = new MembershipIterations(new MembershipBounds(sources), targetJava);
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                TextTransform transform = summary(method);
                if (transform != null) {
                    helpers.put(method, transform);
                    names.add(method.getNameAsString());
                }
            }
        }
    }

    public static TextTransforms of(List<SourceFile> sources, int targetJava) {
        TextTransforms cached = CACHE.get(sources, files -> new TextTransforms(files, targetJava));
        return cached.release == targetJava ? cached : new TextTransforms(sources, targetJava);
    }

    public synchronized Analysis analysis(SourceFile file) {
        return files.computeIfAbsent(file, this::scan);
    }

    public record Analysis(List<Finding> findings, Set<Node> covered) {
        private static final Analysis EMPTY = new Analysis(List.of(), Set.of());
    }

    public record Finding(Expression site, TextTransform transform, Node input, Node loop, Expression helper) {
        public int position() {
            return site.getBegin().map(start -> start.line).orElse(0);
        }
    }

    public static TextTransform summary(MethodDeclaration method) {
        if (method.getParameters().size() != 1 || !CallFrame.fixed(method)
                || method.isSynchronized() || !LibraryTypes.compatible(method.getParameter(0).getType(), "java.lang.String")) {
            return null;
        }
        BlockStmt body = method.getBody().orElse(null);
        if (body == null || body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt result)
                || result.getExpression().isEmpty()) {
            return null;
        }
        TextTransform transform = TextTransform.of(Nodes.unwrap(result.getExpression().orElseThrow()));
        return transform != null && transform.stableInput() == method.getParameter(0) ? transform : null;
    }

    public TextTransform delegated(MethodCallExpr call) {
        if (call.getArguments().size() != 1 || !names.contains(call.getNameAsString())) {
            return null;
        }
        if (graph == null) {
            graph = CallGraph.of(sources);
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        return targets.size() == 1 ? helpers.get(targets.getFirst()) : null;
    }

    public static final class Results {
        private final List<Finding> findings = new ArrayList<>();
        private final Set<Node> covered = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<Node, Set<Expression>> seen = new IdentityHashMap<>();

        public void add(Finding finding) {
            // Для parseInt(text.strip()) выносим всё выражение. Каждую операцию учитываем один раз за цикл.
            Node current = finding.transform().input();
            while (current != null && current != finding.site()) {
                covered.add(current);
                current = current.getParentNode().orElse(null);
            }
            covered.add(finding.site());
            if (seen.computeIfAbsent(finding.loop(), ignored -> new HashSet<>()).add(finding.site())) {
                findings.add(finding);
            }
        }

        public Analysis finish() {
            if (findings.isEmpty()) {
                return Analysis.EMPTY;
            }
            findings.sort(Comparator.comparingInt(Finding::position));
            return new Analysis(List.copyOf(findings), Collections.unmodifiableSet(covered));
        }
    }

    public Analysis scan(SourceFile source) {
        Results result = new Results();
        for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
            if (ConversionKinds.owner(creation.getType().getNameAsString(), "new") != null) {
                inspect(creation, TextTransform.of(creation), null, result);
            }
        }
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (result.covered.contains(call)) {
                continue;
            }
            TextTransform direct = TextTransform.of(call);
            if (direct != null) {
                inspect(call, direct, null, result);
                continue;
            }
            TextTransform helper = delegated(call);
            if (helper != null) {
                TextTransform input = TextTransform.onString(call.getArgument(0), helper.operation());
                if (input != null) {
                    TextTransform work = new TextTransform(input.input(), helper.operation(),
                            helper.defaultLocale() || input.defaultLocale());
                    inspect(call, work, helper.input(), result);
                }
            }
        }
        return result.finish();
    }

    public void inspect(Expression site, TextTransform work, Expression helper, Results result) {
        if (work == null || TestClasses.isInside(site)) {
            return;
        }
        Node input = work.stableInput();
        if (input == null) {
            return;
        }
        Node loop = iterations.repeated(site, input);
        if (loop == null || ConstantValues.isUnreachable(site, null)) {
            return;
        }
        result.add(new Finding(site, work, input, loop, helper));
    }
}
