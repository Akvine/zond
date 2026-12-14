package ru.akvine.zond.models;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Данные только для расширенного отчёта. Не участвуют в выборе пути или лимитов анализа. */
public final class AnalysisStatistics {
    private final Map<Node, String> paths = new IdentityHashMap<>();
    private final Set<String> visited = ConcurrentHashMap.newKeySet();
    private final Map<String, Set<String>> limited = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();
    private final Map<String, String> causes = new ConcurrentHashMap<>();
    private final int total;

    public AnalysisStatistics(List<SourceFile> files) {
        int declarations = 0;
        for (SourceFile file : files) {
            paths.put(file.unit(), file.path().toString());
            declarations += file.nodesOf(CallableDeclaration.class).size();
        }
        total = declarations;
    }

    public void cause(Violation issue, Node origin) {
        causes.put(key(issue), location(origin));
    }

    public String cause(Violation issue) {
        return causes.getOrDefault(key(issue), "");
    }

    public void visit(Node method) {
        visited.add(location(method));
    }

    public void limit(Node method, String reason) {
        limited.computeIfAbsent(reason, ignored -> ConcurrentHashMap.newKeySet()).add(location(method));
    }

    public void count(String key) {
        counts.computeIfAbsent(key, ignored -> new LongAdder()).increment();
    }

    public List<String> summary() {
        List<String> lines = new ArrayList<>();
        lines.add("Объявлений методов и конструкторов " + total + ", посещено анализом потока данных " + visited.size());
        new TreeMap<>(limited).forEach((reason, sites) -> lines.add(reason + " · " + sites.size()
                + " (" + String.join(", ", sites.stream().sorted().limit(3).toList()) + ")"));
        new TreeMap<>(counts).forEach((key, count) -> lines.add(key + " · " + count.sum()));
        return List.copyOf(lines);
    }

    public String location(Node node) {
        String path = node.findCompilationUnit().map(paths::get).orElse("?");
        return path + ":" + node.getBegin().map(p -> p.line + ":" + p.column).orElse("?");
    }

    public static String key(Violation issue) {
        FindingEvidence evidence = issue.evidence();
        return issue.file() + "#" + issue.line() + "#" + evidence.column() + "#"
                + evidence.endLine() + "#" + evidence.endColumn() + "#" + issue.ruleCode();
    }
}
