package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;

import java.math.BigDecimal;
import java.util.Set;

/** Выявляет данные, разрешённые схемой отправителя и выходящие за пределы схемы получателя. */
public final class ApiSchemaBounds {
    private static final Set<String> UNSUPPORTED = Set.of("allOf", "anyOf", "oneOf", "not", "if", "then", "else",
            "pattern", "patternProperties", "dependentSchemas", "contains", "prefixItems", "$dynamicRef", "$id",
            "discriminator", "dependentRequired", "unevaluatedItems", "unevaluatedProperties", "propertyNames");

    private ApiSchemaBounds() {
    }

    public static boolean simple(YamlNode node) {
        return node.exists() && !node.isScalar() && node.entries().keySet().stream().noneMatch(UNSUPPORTED::contains);
    }

    public static String mismatch(YamlNode sent, YamlNode accepted) {
        ApiValueDomain source = ApiValueDomain.of(sent);
        ApiValueDomain target = ApiValueDomain.of(accepted);
        if (source == null || target == null) {
            return "";
        }
        String scalar = source.outside(target);
        if (!scalar.isEmpty() || source.finite() != null) {
            return scalar;
        }
        if (source.types().contains("array") && accepted.get("uniqueItems").is("true")
                && !sent.get("uniqueItems").is("true") && !sent.get("items").is("false")
                && permits(sent, "maxItems", 2)) {
            return "получатель запрещает повторяющиеся элементы массива";
        }
        for (String type : source.types()) {
            String suffix = switch (type) {
                case "array" -> "Items";
                case "object" -> "Properties";
                case "string" -> "Length";
                default -> "";
            };
            if (!suffix.isEmpty()) {
                String size = size(sent, accepted, suffix);
                if (!size.isEmpty()) {
                    return size;
                }
            }
        }
        return "";
    }

    public static boolean permits(YamlNode source, String maximum, int count) {
        BigDecimal limit = ApiNumberDomain.number(source.get(maximum));
        return limit == null || limit.compareTo(BigDecimal.valueOf(count)) >= 0;
    }

    private static String size(YamlNode source, YamlNode target, String suffix) {
        String minKey = "min" + suffix;
        String maxKey = "max" + suffix;
        BigDecimal minimum = ApiNumberDomain.number(target.get(minKey));
        BigDecimal former = ApiNumberDomain.number(source.get(minKey));
        BigDecimal prior = ApiNumberDomain.number(source.get(maxKey));
        BigDecimal maximum = ApiNumberDomain.number(target.get(maxKey));
        BigDecimal guaranteed = former == null ? BigDecimal.ZERO : former;
        if (suffix.equals("Properties")) {
            guaranteed = guaranteed.max(BigDecimal.valueOf(source.get("required").items().size()));
            if (source.get("additionalProperties").is("false")) {
                BigDecimal declared = BigDecimal.valueOf(source.get("properties").entries().size());
                prior = prior == null ? declared : prior.min(declared);
            }
        }
        if (suffix.equals("Items") && source.get("items").is("false")) {
            prior = BigDecimal.ZERO;
        }
        if (minimum != null && minimum.compareTo(guaranteed) > 0) {
            return "получатель задаёт более строгий " + minKey;
        }
        if (maximum != null && (prior == null || maximum.compareTo(prior) < 0)) {
            return "получатель задаёт более строгий " + maxKey;
        }
        return "";
    }
}
