package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractConfigRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Component
public class StacktraceExposureRule extends AbstractConfigRule {
    // Свойство и значение, при котором подробности ошибки попадают в ответ
    public record Exposure(String enabled, String detail) {}

    private static final Map<String, Exposure> EXPOSING_VALUES = Map.of(
            "server.error.include-stacktrace", new Exposure("always", "стек вызовов"),
            "server.error.include-exception", new Exposure("true", "тип исключения"),
            "server.error.include-message", new Exposure("always", "текст ошибки"),
            "server.error.include-binding-errors", new Exposure("always", "подробности ошибок привязки параметров"));

    @Override
    public String code() {
        return RuleCodes.STACKTRACE_EXPOSURE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует файлы настроек и ищет выдачу стека и текста ошибок в HTTP-ответе";
    }

    @Override
    public List<Violation> checkConfig(ConfigFile configFile) {
        if (configFile.isNonProduction()) {
            return List.of();
        }
        return EXPOSING_VALUES.entrySet().stream()
                .flatMap(setting -> configFile.productionValues(setting.getKey()).stream()
                        .filter(property -> setting.getValue().enabled().equalsIgnoreCase(property.value()))
                        .map(property -> violation(configFile, property.line(),
                                property.key() + "=" + property.value() + ". Стандартный обработчик может включить в ответ "
                                        + setting.getValue().detail() + ". Проверьте контракт ответа для рабочего профиля.")))
                .sorted(Comparator.comparingInt(Violation::line))
                .toList();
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
