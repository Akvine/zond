package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.ErrorPath;
import ru.akvine.zond.rules.support.ParallelPipelines;
import ru.akvine.zond.rules.support.ProxyAnnotations;
import ru.akvine.zond.rules.support.ProxyAnnotations.SelfInvocation;
import ru.akvine.zond.rules.support.SelfTransactions;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Прямой вызов метода того же экземпляра обходит Spring-прокси. */
public abstract class AbstractSelfInvocationRule extends AbstractRule implements ProjectRule {
    public abstract Set<String> annotations();

    public abstract Optional<String> consequence(SelfInvocation invocation, SelfTransactions transactions);

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> violations = new ArrayList<>();
        ErrorPath paths = explainPaths() ? new ErrorPath(sources) : null;
        for (SourceFile source : sources) {
            for (ClassOrInterfaceDeclaration type : source.nodesOf(ClassOrInterfaceDeclaration.class)) {
                List<SelfInvocation> calls = ProxyAnnotations.selfInvocations(type, annotations());
                if (calls.isEmpty()) {
                    continue;
                }
                ParallelPipelines streams = ParallelPipelines.of(source);
                SelfTransactions transactions = new SelfTransactions(type, streams);
                for (SelfInvocation invocation : calls) {
                    if (streams.skipped(invocation.call())) {
                        continue;
                    }
                    consequence(invocation, transactions).ifPresent(reason ->
                            violations.add(explain(source, invocation, reason, paths)));
                }
            }
        }
        return violations;
    }

    public Violation explain(SourceFile source, SelfInvocation invocation, String reason, ErrorPath paths) {
        String annotation = invocation.annotation().getName().getIdentifier();
        Violation issue = violation(source, invocation.call(),
                "Вызов @" + annotation + "-метода '" + invocation.callee().getNameAsString()
                        + "' из метода '" + invocation.caller().getNameAsString()
                        + "' того же объекта идёт в обход Spring-прокси, поэтому " + reason);
        if (paths == null) {
            return issue;
        }
        return paths.selfInvocation(issue, invocation.call(), invocation.callee(), annotation);
    }
}
