package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractEntityMethodWithRelationsRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.Set;

@Component
public class EntityToStringWithRelationsRule extends AbstractEntityMethodWithRelationsRule {

    @Override
    public String code() {
        return RuleCodes.ENTITY_TO_STRING_WITH_RELATIONS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет toString сущностей, который выводит поля-связи";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    protected Set<String> methodNames() {
        return Set.of("toString");
    }

    @Override
    protected String lombokAnnotation() {
        return "ToString";
    }

    @Override
    protected String message(String entity, String source, String relations) {
        return source + " сущности '" + entity + "' выводит связи (" + relations + "). Запись в лог"
                + " может вызвать дополнительную загрузку, LazyInitializationException или рекурсию."
                + " Исключите связи из toString";
    }
}
