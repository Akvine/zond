package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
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
import ru.akvine.zond.rules.support.StreamSources.Kind;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class SingleByteIoRule extends AbstractRule implements ProjectRule {
    private final int targetJava;

    public SingleByteIoRule() {
        this(0);
    }

    @Autowired
    public SingleByteIoRule(@Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public String code() {
        return RuleCodes.SINGLE_BYTE_IO_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторяющиеся чтения и записи по одному байту или символу в файлах, каналах и потоках";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> violations = new ArrayList<>();
        Map<Node, Set<Expression>> seen = new IdentityHashMap<>();
        IoExecutions executions = null;
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        for (SourceFile file : sources) {
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (!TransferSize.candidate(call) || !RepeatedExecutions.active(call) || TestClasses.isFixture(file, call)) {
                    continue;
                }
                if (executions == null) {
                    executions = new IoExecutions(sources, targetJava);
                }
                IoExecutions.Proof proof = executions.transfer(call);
                if (proof != null && seen.computeIfAbsent(proof.iteration(),
                        ignored -> Collections.newSetFromMap(new IdentityHashMap<>())).add(proof.origin().creation())) {
                    Violation finding = report(file, call, proof);
                    if (steps != null) {
                        proof.describe(steps, call, false);
                        finding = steps.finish(finding);
                    }
                    violations.add(finding);
                }
            }
        }
        return violations;
    }

    public Violation report(SourceFile file, MethodCallExpr call, IoExecutions.Proof proof) {
        Kind kind = proof.origin().kind();
        boolean writing = TransferSize.writing(call);
        String action = writing ? "записывает" : "читает";
        String prefix = "Метод " + call.getNameAsString() + " в цикле " + action
                + (kind.text() ? " по одному символу" : " по одному байту")
                + " через " + proof.origin().label() + ". ";
        String advice = switch (kind) {
            case READER, WRITER -> "Частые вызовы увеличивают затраты на обработку текста. "
                    + "Передавайте символы блоками или используйте " + (writing ? "BufferedWriter" : "BufferedReader") + ".";
            case CHANNEL -> "При такой позиции и границе ByteBuffer каждый вызов передаёт один байт."
                    + " Заполняйте буфер блоками и учитывайте частичную передачу данных.";
            case RANDOM -> "При последовательном доступе используйте массив байтов и обрабатывайте данные блоками.";
            default -> (kind.remote() ? "Проверьте, есть ли буфер у источника. "
                    : "Мелкие операции с файлом увеличивают число обращений к системе. ")
                    + "Передавайте данные блоками или используйте "
                    + (writing ? "BufferedOutputStream" : "BufferedInputStream") + ".";
        };
        Violation finding = violation(file, call.getName(), prefix + advice);
        if (kind.text()) {
            finding = finding.withLevel(ErrorLevel.INFO);
        }
        return kind.remote() || !proof.exact() ? finding.withConfidence(Confidence.PROBABLE) : finding;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
