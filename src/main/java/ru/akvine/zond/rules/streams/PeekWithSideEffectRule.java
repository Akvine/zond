package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

@Component
public class PeekWithSideEffectRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.PEEK_WITH_SIDE_EFFECT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет изменения элементов и внешнего состояния в Stream.peek()";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        Map<CompilationUnit, Path> paths = new IdentityHashMap<>();
        boolean explain = explainPaths();
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!PeekPipeline.matches(call, sources)) {
                    continue;
                }
                Node write = new PeekEffects(sources).first(call.getArgument(0));
                if (write == null) {
                    continue;
                }
                String message = "В peek() меняется элемент потока или состояние за пределами обработчика. "
                        + PeekPipeline.consequence(call)
                        + " Перенесите необходимое действие в отдельный проход или явную терминальную операцию.";
                Violation finding = violation(source, call.getName(), message);
                if (explain) {
                    if (paths.isEmpty()) {
                        sources.forEach(file -> paths.put(file.unit(), file.path()));
                    }
                    Path destination = write.findCompilationUnit().map(paths::get).orElse(source.path());
                    finding = finding.withSteps(List.of(
                            new Violation.Step(source.path(), line(call.getName()), "обработчик Stream.peek()", 0),
                            new Violation.Step(destination, line(write), "изменение состояния", 0)));
                }
                findings.add(finding);
            }
        }
        return findings;
    }

    public static int line(Node node) {
        return node.getBegin().map(position -> position.line).orElse(1);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.STREAM;
    }
}
