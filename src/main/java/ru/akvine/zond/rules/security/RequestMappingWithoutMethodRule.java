package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.routes.FeignSettings;
import ru.akvine.zond.rules.support.routes.MappedRoutes;

import java.util.List;

@Component
public class RequestMappingWithoutMethodRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.REQUEST_MAPPING_WITHOUT_METHOD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет @RequestMapping на методе без указания HTTP-метода";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodDeclaration.class).stream()
                .filter(method -> Mappings.find(method)
                        .filter(mapping -> Mappings.isRequestMapping(mapping) && Mappings.methods(mapping).isEmpty())
                        .isPresent())
                .filter(method -> method.findAncestor(ClassOrInterfaceDeclaration.class)
                        .flatMap(FeignSettings::declaration).isEmpty())
                .filter(method -> MappedRoutes.type(method).map(mapping -> Mappings.methods(mapping).isEmpty())
                        .orElse(true))
                .map(method -> violation(sourceFile, method,
                        "@RequestMapping на методе '" + method.getNameAsString() + "' не ограничивает HTTP-методы."
                                + " Обработчик может принять GET, POST и DELETE на один адрес."
                                + " Укажите ожидаемые методы явно в аннотации метода или класса"))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }
}
