package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.ErrorPath;
import ru.akvine.zond.rules.support.ProxyAnnotations;
import ru.akvine.zond.rules.support.ProxyAnnotations.SelfInvocation;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Прямой вызов метода того же класса обходит Spring-прокси. */
public abstract class AbstractSelfInvocationRule extends AbstractRule {
    protected abstract Set<String> annotations();

    protected abstract String consequence(String annotation);

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            for (SelfInvocation invocation : ProxyAnnotations.selfInvocations(type, annotations())) {
                String annotation = invocation.annotation().getName().getIdentifier();
                Violation issue = violation(sourceFile, invocation.call(),
                        "Вызов @" + annotation + "-метода '" + invocation.callee().getNameAsString()
                                + "' из метода '" + invocation.caller().getNameAsString()
                                + "' того же класса идет в обход Spring-прокси: " + consequence(annotation));
                violations.add(explainPaths()
                        ? ErrorPath.selfInvocation(issue, sourceFile, invocation.call(), invocation.callee(), annotation)
                        : issue);
            }
        }
        return violations;
    }
}
