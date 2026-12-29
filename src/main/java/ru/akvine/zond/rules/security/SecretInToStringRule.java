package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProtectedProperties;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.Member;
import ru.akvine.zond.rules.support.privacy.RenderedTypes;
import ru.akvine.zond.rules.support.privacy.RenderProjection;

import java.util.ArrayList;
import java.util.List;

@Component
public class SecretInToStringRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.SECRET_IN_TO_STRING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет пароли и токены, которые попадают в toString()";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProtectedProperties properties = ProtectedProperties.of(sourceFiles);
        RenderedTypes rendered = new RenderedTypes(properties);
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
                if (type instanceof ClassOrInterfaceDeclaration || type instanceof RecordDeclaration) {
                    check(source, type, rendered, findings);
                }
            }
        }
        return findings;
    }

    public void check(SourceFile source, TypeDeclaration<?> type, RenderedTypes rendered,
                      List<Violation> findings) {
        for (RenderedTypes.Published published : rendered.declared(type)) {
            Member field = published.field().member();
            String advice = type instanceof ClassOrInterfaceDeclaration owner && RenderProjection.generated(owner)
                    ? "Уточните состав полей через @ToString.Exclude."
                    : "Верните строку без открытого значения или примените маскирование.";
            findings.add(violation(source, field.declaration(), "Поле '" + field.name()
                    + "' используется в toString() типа '" + type.getNameAsString()
                    + "' и может попасть в журналы. " + advice));
        }
    }

    // О том, что поле хранит секрет, говорит только его имя
    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }
}
