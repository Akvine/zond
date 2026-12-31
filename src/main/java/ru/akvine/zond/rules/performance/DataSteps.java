package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.InvocationFrame;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Координаты шагов из разных файлов. В действия не попадают SQL, литералы и значения параметров. */
public final class DataSteps {
    private final Map<CompilationUnit, Path> paths = new IdentityHashMap<>();
    private final List<Violation.Step> steps = new ArrayList<>();
    private final List<SourceFile> sources;

    public DataSteps(List<SourceFile> sources) {
        this.sources = sources;
    }

    public static Node location(Node site) {
        return site instanceof MethodCallExpr call ? call.getName() : site;
    }

    public void add(Node site, String action) {
        if (paths.isEmpty()) {
            for (SourceFile source : sources) {
                paths.put(source.unit(), source.path());
            }
        }
        Path path = site.findCompilationUnit().map(paths::get).orElse(null);
        if (path == null) {
            return;
        }
        int line = location(site).getBegin().map(position -> position.line).orElse(1);
        steps.add(new Violation.Step(path, line, action, 0));
    }

    public void calls(List<MethodCallExpr> calls, String action) {
        for (MethodCallExpr call : calls) {
            add(call.getName(), action + " через " + call.getNameAsString() + "(...)");
        }
    }

    /** Поднимаемся от источника до общего вызова, затем спускаемся к использованию аргумента. */
    public void transfers(InvocationFrame source, InvocationFrame target, String object) {
        Map<InvocationFrame, Integer> callers = new IdentityHashMap<>();
        List<MethodCallExpr> arguments = new ArrayList<>();
        for (InvocationFrame frame = target; frame != null; frame = frame.parent()) {
            callers.put(frame, arguments.size());
            if (frame.invocation() != null) {
                arguments.add(frame.invocation());
            }
        }
        InvocationFrame current = source;
        while (current != null && !callers.containsKey(current)) {
            if (current.invocation() != null) {
                add(current.invocation(), "Возврат " + object + " из " + current.invocation().getNameAsString() + "(...)");
            }
            current = current.parent();
        }
        for (int i = callers.getOrDefault(current, 0) - 1; i >= 0; i--) {
            MethodCallExpr call = arguments.get(i);
            add(call, "Передача " + object + " в " + call.getNameAsString() + "(...)");
        }
    }

    public Violation finish(Violation finding) {
        Violation result = finding.withSteps(steps);
        steps.clear();
        return result;
    }
}
