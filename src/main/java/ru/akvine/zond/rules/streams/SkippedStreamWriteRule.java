package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.StreamDemand;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

@Component
public final class SkippedStreamWriteRule extends AbstractRule implements ProjectRule {
    private final int targetJava;

    public SkippedStreamWriteRule() {
        this(0);
    }

    @Autowired
    public SkippedStreamWriteRule(@Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public String code() {
        return RuleCodes.SKIPPED_STREAM_WRITE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет записи и изменения состояния в обработчиках Stream, которые могут не выполниться "
                + "из-за count() или limit(0)";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        Map<CompilationUnit, Path> paths = new IdentityHashMap<>();
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                // peek уже проверяется PeekWithSideEffectRule, в том числе для короткого замыкания.
                if (call.getNameAsString().equals("peek")) {
                    continue;
                }
                StreamDemand demand = StreamDemand.at(call, targetJava);
                if (!demand.skipped() || demand.reason() == StreamDemand.Reason.EMPTY_INPUT
                        || ConstantValues.isUnreachable(call, null)) {
                    continue;
                }
                Node write = new PeekEffects(sources).first(call.getArgument(0));
                if (write == null) {
                    continue;
                }
                String operation = call.getNameAsString() + "()";
                String reason = demand.reason() == StreamDemand.Reason.SIZE_ONLY
                        ? "count() может получить размер потока без вызова обработчика"
                        : "limit(0) не запрашивает элементы у обработчика";
                Violation finding = violation(source, call.getName(), "Изменение состояния в " + operation
                        + " может быть пропущено. " + reason + ". Выполните обязательную запись в цикле или forEach().");
                if (explainPaths()) {
                    if (paths.isEmpty()) {
                        sources.forEach(file -> paths.put(file.unit(), file.path()));
                    }
                    Path destination = write.findCompilationUnit().map(paths::get).orElse(source.path());
                    finding = finding.withSteps(List.of(
                            new Violation.Step(source.path(), line(call.getName()), "обработчик " + operation, 0),
                            new Violation.Step(destination, line(write), "изменение состояния", 0),
                            new Violation.Step(source.path(), line(demand.terminal().getName()), reason, 0)));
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
    public Confidence confidence() {
        return Confidence.PROBABLE;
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
