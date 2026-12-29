package ru.akvine.zond.config;

import ru.akvine.zond.rules.RuleCodes;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Одинаковая обработка списка проверок в CLI, браузере и программном интерфейсе. */
public final class RuleSelection {
    public static final String PRIVACY = "privacy";

    private static final Set<String> PRIVACY_RULES = Set.of(
            RuleCodes.HARDCODED_CREDENTIALS_RULE_CODE,
            RuleCodes.SECRET_IN_TO_STRING_RULE_CODE,
            RuleCodes.SENSITIVE_DATA_LOGGING_RULE_CODE,
            RuleCodes.SECRET_IN_CONFIG_RULE_CODE,
            RuleCodes.DOCKER_SECRET_IN_IMAGE_RULE_CODE,
            RuleCodes.COMPOSE_SECRET_IN_ENVIRONMENT_RULE_CODE,
            RuleCodes.KUBERNETES_SECRET_IN_MANIFEST_RULE_CODE,
            RuleCodes.CI_SECRET_IN_VARIABLES_RULE_CODE,
            RuleCodes.SECRET_IN_REQUEST_PARAMETER_RULE_CODE,
            RuleCodes.HELM_VALUES_SECRET_RULE_CODE,
            RuleCodes.PRIVATE_KEY_IN_PROJECT_RULE_CODE,
            RuleCodes.EMBEDDED_CREDENTIAL_RULE_CODE,
            RuleCodes.RESOURCE_CREDENTIAL_RULE_CODE,
            RuleCodes.EMBEDDED_EMAIL_RULE_CODE,
            RuleCodes.EMBEDDED_PERSONAL_DATA_RULE_CODE,
            RuleCodes.PERSONAL_DATA_LOGGING_RULE_CODE,
            RuleCodes.SENSITIVE_EXCEPTION_MESSAGE_RULE_CODE);

    private RuleSelection() {
    }

    public static Stream<String> references(String provided) {
        return Arrays.stream(provided.split("[,;\\s]+")).filter(name -> !name.isBlank());
    }

    public static List<String> unknown(String provided, Predicate<String> registered) {
        return references(provided).filter(name -> !PRIVACY.equalsIgnoreCase(name) && !registered.test(name)).toList();
    }

    public static Set<String> expand(String provided) {
        return references(provided).map(name -> name.toLowerCase(Locale.ROOT))
                .flatMap(name -> name.equals(PRIVACY) ? PRIVACY_RULES.stream() : Stream.of(name))
                .collect(Collectors.toUnmodifiableSet());
    }
}
