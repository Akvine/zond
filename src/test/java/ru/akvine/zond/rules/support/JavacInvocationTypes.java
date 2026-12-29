package ru.akvine.zond.rules.support;

import com.github.javaparser.Range;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Независимый вывод типов javac. В памяти разбирается только переданный тестовый пример. */
public final class JavacInvocationTypes extends TreePathScanner<Void, Void> {
    private final Trees trees;
    private final CompilationUnitTree unit;
    private final Map<Range, String> results = new HashMap<>();

    public JavacInvocationTypes(JavacTask compiler, CompilationUnitTree unit) {
        this.trees = Trees.instance(compiler);
        this.unit = unit;
    }

    public static Map<Range, String> of(String code) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> issues = new DiagnosticCollector<>();
        JavaFileObject sample = new SimpleJavaFileObject(URI.create("string:///Study.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return code;
            }
        };
        try (StandardJavaFileManager files = compiler.getStandardFileManager(issues, Locale.ROOT, null)) {
            JavacTask task = (JavacTask) compiler.getTask(null, files, issues,
                    List.of("-proc:none", "-Xlint:none", "--release", "21"), null, List.of(sample));
            CompilationUnitTree unit = task.parse().iterator().next();
            task.analyze();
            assertThat(issues.getDiagnostics()).noneMatch(issue -> issue.getKind() == Diagnostic.Kind.ERROR);
            JavacInvocationTypes scan = new JavacInvocationTypes(task, unit);
            scan.scan(unit, null);
            return Map.copyOf(scan.results);
        }
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
        SourcePositions positions = trees.getSourcePositions();
        long first = positions.getStartPosition(unit, invocation);
        long last = positions.getEndPosition(unit, invocation) - 1;
        if (first >= 0 && last >= first) {
            LineMap lines = unit.getLineMap();
            Range range = Range.range((int) lines.getLineNumber(first), (int) lines.getColumnNumber(first),
                    (int) lines.getLineNumber(last), (int) lines.getColumnNumber(last));
            results.put(range, trees.getTypeMirror(getCurrentPath()).toString());
        }
        return super.visitMethodInvocation(invocation, unused);
    }
}
