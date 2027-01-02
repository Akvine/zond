package ru.akvine.zond.models;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/** Данные только для расширенного отчёта. Не участвуют в выборе пути или лимитов анализа. */
public final class AnalysisStatistics {
    private final Map<Node, FileInfo> files = new IdentityHashMap<>();
    private final Set<Site> visited = ConcurrentHashMap.newKeySet();
    private final Map<String, Set<Site>> limited = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();
    private final Map<String, String> causes = new ConcurrentHashMap<>();
    private final int total;
    private final int testDeclarations;

    public record FileInfo(String path, boolean test) {
        private static final FileInfo UNKNOWN = new FileInfo("?", false);
    }

    /** Одна ссылка на путь для всех методов файла. Строки с координатами нужны только в самом отчёте. */
    public record Site(FileInfo file, int line, int column) {
        private static final Comparator<Site> ORDER = Comparator.comparing((Site site) -> site.file.path())
                .thenComparingInt(Site::line).thenComparingInt(Site::column);

        public String location() {
            return file.path() + ":" + (line > 0 ? line + ":" + column : "?");
        }
    }

    public AnalysisStatistics(List<SourceFile> files) {
        this(files, file -> TestPaths.isTest(file.path()));
    }

    public AnalysisStatistics(List<SourceFile> sources, Predicate<SourceFile> tests) {
        int declarations = 0;
        int inTests = 0;
        for (SourceFile source : sources) {
            boolean test = tests.test(source);
            files.put(source.unit(), new FileInfo(source.path().toString(), test));
            int count = source.nodesOf(CallableDeclaration.class).size();
            declarations += count;
            if (test) {
                inTests += count;
            }
        }
        total = declarations;
        testDeclarations = inTests;
    }

    public void cause(Violation issue, Node origin) {
        causes.put(key(issue), location(origin));
    }

    public String cause(Violation issue) {
        return causes.getOrDefault(key(issue), "");
    }

    public void visit(Node method) {
        visited.add(site(method));
    }

    public void limit(Node method, String reason) {
        limited.computeIfAbsent(reason, ignored -> ConcurrentHashMap.newKeySet()).add(site(method));
    }

    public void count(String key) {
        counts.computeIfAbsent(key, ignored -> new LongAdder()).increment();
    }

    public List<String> summary() {
        List<String> lines = new ArrayList<>();
        lines.add("Объявлений методов и конструкторов " + total + ", посещено анализом потока данных " + visited.size());
        if (testDeclarations > 0) {
            long tests = visited.stream().filter(site -> site.file().test()).count();
            long main = visited.stream().filter(site -> !site.file().test() && site.file() != FileInfo.UNKNOWN).count();
            lines.add("Посещено объявлений в основных исходниках " + main + " из " + (total - testDeclarations)
                    + ", в тестовых исходниках " + tests + " из " + testDeclarations);
        }
        new TreeMap<>(limited).forEach((reason, sites) -> lines.add(reason + " · " + sites.size()
                + " (" + String.join(", ", sites.stream().sorted(Site.ORDER).limit(3).map(Site::location).toList()) + ")"));
        new TreeMap<>(counts).forEach((key, count) -> lines.add(key + " · " + count.sum()));
        return List.copyOf(lines);
    }

    private Site site(Node node) {
        FileInfo source = node.findCompilationUnit().map(files::get).orElse(FileInfo.UNKNOWN);
        return node.getBegin().map(position -> new Site(source, position.line, position.column))
                .orElseGet(() -> new Site(source, 0, 0));
    }

    public String location(Node node) {
        return site(node).location();
    }

    public static String key(Violation issue) {
        FindingEvidence evidence = issue.evidence();
        return issue.file() + "#" + issue.line() + "#" + evidence.column() + "#"
                + evidence.endLine() + "#" + evidence.endColumn() + "#" + issue.ruleCode();
    }
}
