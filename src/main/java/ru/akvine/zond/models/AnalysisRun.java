package ru.akvine.zond.models;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Статистика одной проверки. У каждого узла свой запуск, в том числе при параллельной работе сканеров. */
public final class AnalysisRun {
    private static final DataKey<AnalysisRun> KEY = new DataKey<>() {};
    private final Set<String> visited = ConcurrentHashMap.newKeySet();
    private final Map<String,Set<String>> limited = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();
    private final Map<String, String> causes = new ConcurrentHashMap<>();

    private static String key(Violation v) { return v.file() + "#" + v.line() + "#" + v.ruleCode(); }

    public void cause(Violation issue, Node origin) {
        if (origin != null) causes.put(key(issue), location(origin));
    }

    public String cause(Violation issue) { return causes.getOrDefault(key(issue), ""); }
    private final int total;
    private final Map<Node,String> paths = new IdentityHashMap<>();
    private final int eventLimit;
    private final int contextLimit;
    private volatile boolean partial;
    public final MethodStore store;

    public AnalysisRun(List<SourceFile> files, MethodStore store, int memoryMb) {
        this.store = store;
        long available = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        long budget = memoryMb > 0 ? Math.min(memoryMb, available) : available / 8;
        eventLimit = (int) Math.clamp(budget * 16, 512L, 4096L);
        contextLimit = (int) Math.clamp(budget * 96, 256L, 12_000L);
        int n = 0;
        for (var file : files) {
            file.unit().setData(KEY, this);
            paths.put(file.unit(), file.path().toString());
            n += file.findAll(CallableDeclaration.class).size();
        }
        total = n;
    }

    public static Optional<AnalysisRun> of(Node node) {
        return node == null ? Optional.empty() : node.findCompilationUnit().filter(u -> u.containsData(KEY))
                .map(u -> u.getData(KEY));
    }

    public int eventLimit() { return eventLimit; }
    public int contextLimit() { return contextLimit; }
    public boolean partial() { return partial; }

    public static void failed(Node method) {
        of(method).ifPresent(r -> r.partial = true);
        limit(method,"Ошибка интерпретации метода");
    }

    private String location(Node node) {
        return node.findCompilationUnit().map(paths::get).orElse("?") + ":" + node.getBegin()
                .map(p -> p.line + ":" + p.column).orElse("?");
    }

    public static void visit(Node method) { of(method).ifPresent(r -> r.visited.add(r.location(method))); }

    public static void limit(Node method, String reason) {
        of(method).ifPresent(r -> r.limited.computeIfAbsent(reason, k -> ConcurrentHashMap.newKeySet())
                .add(r.location(method)));
    }

    public void count(String key) { counts.computeIfAbsent(key, k -> new LongAdder()).increment(); }

    public List<String> summary() {
        List<String> lines = new ArrayList<>();
        lines.add("Объявлений методов и конструкторов " + total + ", посещено анализом потока данных " + visited.size());
        new TreeMap<>(limited).forEach((reason, sites) -> lines.add(reason + " · " + sites.size()
                + " (" + String.join(", ", sites.stream().sorted().limit(3).toList()) + ")"));
        new TreeMap<>(counts).forEach((key, count) -> lines.add(key + " · " + count.sum()));
        return List.copyOf(lines);
    }
}
