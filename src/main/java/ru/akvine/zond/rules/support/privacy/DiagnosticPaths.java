package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation.Step;

import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Координаты передаются между методами без сериализации AST и исходных выражений. */
public final class DiagnosticPaths {
    private final Map<CompilationUnit, Path> files = new IdentityHashMap<>();

    public DiagnosticPaths(List<SourceFile> sources) {
        for (SourceFile source : sources) {
            files.put(source.unit(), source.path());
        }
    }

    public PrivateValue through(PrivateValue value, Node site, String action) {
        if (!value.disclosed() || site == null || files.isEmpty()) {
            return value;
        }
        Path path = site.findCompilationUnit().map(files::get).orElse(null);
        int line = site.getBegin().map(position -> position.line).orElse(0);
        if (path == null || line <= 0) {
            return value;
        }
        return value.step(new Step(path, line, action, 0));
    }
}
