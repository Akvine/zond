package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/** Значения, которые реально допускают type, enum, const и числовые ограничения вместе. */
public record ApiValueDomain(YamlNode schema, Set<String> types, Set<Scalar> finite, ApiNumberDomain numbers) {
    private static final Set<String> DEFAULT_TYPES = Set.of("string", "boolean", "null", "number", "array", "object");
    private static final int MAX_ENUM = 8192;

    public record Scalar(String type, Object value) {
        public static Scalar of(YamlNode node) {
            return switch (node.scalarType()) {
                case NUMBER -> {
                    BigDecimal number = ApiNumberDomain.number(node);
                    yield number == null ? null : new Scalar("number", number);
                }
                case STRING -> new Scalar("string", node.text());
                case BOOLEAN -> new Scalar("boolean", node.is("true"));
                case NULL -> new Scalar("null", null);
                default -> null;
            };
        }
    }

    /** null обозначает неизвестную область. Пустое множество значений обозначает противоречивую схему. */
    public static ApiValueDomain of(YamlNode schema) {
        Set<String> types = types(schema);
        ApiNumberDomain numbers = ApiNumberDomain.of(schema, types.contains("integer") && !types.contains("number"));
        if (numbers == null || types.isEmpty()) {
            return null;
        }
        ApiValueDomain allowed = new ApiValueDomain(schema, types, null, numbers);
        YamlNode enumeration = schema.get("enum");
        YamlNode constant = schema.get("const");
        if (!enumeration.exists() && !constant.exists()) {
            return allowed;
        }
        Set<Scalar> values = new HashSet<>();
        if (enumeration.exists()) {
            if (enumeration.items().size() > MAX_ENUM || enumeration.items().isEmpty()) {
                return null;
            }
            for (YamlNode entry : enumeration.items()) {
                Scalar scalar = Scalar.of(entry);
                if (scalar == null) {
                    return null;
                }
                if (allowed.accepts(scalar)) {
                    values.add(scalar);
                }
            }
        }
        if (constant.exists()) {
            Scalar value = Scalar.of(constant);
            if (value == null) {
                return null;
            }
            boolean valid = allowed.accepts(value) && (!enumeration.exists() || values.contains(value));
            values = valid ? Set.of(value) : Set.of();
        }
        return new ApiValueDomain(schema, types, values, numbers);
    }

    public String outside(ApiValueDomain target) {
        if (finite != null) {
            for (Scalar value : finite) {
                if (!target.accepts(value)) {
                    return "получатель отклонит значение из enum или const";
                }
            }
            return "";
        }
        for (String type : types) {
            if (type.equals("number") || type.equals("integer")) {
                if (numbers.empty()) {
                    continue;
                }
                if (!target.numeric()) {
                    return "получатель не допускает числа";
                }
                String reason = numbers.outside(target.numbers);
                if (!reason.isEmpty()) {
                    return reason;
                }
            } else if (!target.types.contains(type)) {
                return "получатель не допускает тип " + type;
            }
            if (target.finite != null && !coveredBy(type, target.finite)) {
                return "не все значения попадают в допустимое перечисление";
            }
        }
        return "";
    }

    private boolean accepts(Scalar value) {
        if (finite != null) {
            return finite.contains(value);
        }
        if (value.value() instanceof BigDecimal number) {
            return numeric() && numbers.contains(number);
        }
        if (!types.contains(value.type())) {
            return false;
        }
        if (value.value() instanceof String text) {
            BigDecimal length = BigDecimal.valueOf(text.codePointCount(0, text.length()));
            BigDecimal min = ApiNumberDomain.number(schema.get("minLength"));
            BigDecimal max = ApiNumberDomain.number(schema.get("maxLength"));
            return (min == null || min.compareTo(length) <= 0) && (max == null || max.compareTo(length) >= 0);
        }
        return true;
    }

    private boolean numeric() {
        return types.contains("integer") || types.contains("number");
    }

    private boolean coveredBy(String type, Set<Scalar> values) {
        return switch (type) {
            case "boolean" -> values.contains(new Scalar("boolean", true)) && values.contains(new Scalar("boolean", false));
            case "null" -> values.contains(new Scalar("null", null));
            case "number", "integer" -> {
                Set<BigDecimal> decimals = new HashSet<>();
                for (Scalar value : values) {
                    if (value.value() instanceof BigDecimal number) {
                        decimals.add(number);
                    }
                }
                yield numbers.coveredBy(decimals);
            }
            case "string" -> schema.get("maxLength").is("0") && values.contains(new Scalar("string", ""));
            default -> false;
        };
    }

    private static Set<String> types(YamlNode schema) {
        YamlNode type = schema.get("type");
        if (!type.exists()) {
            return DEFAULT_TYPES;
        }
        Set<String> result = new LinkedHashSet<>();
        if (type.isScalar()) {
            result.add(type.text());
        }
        type.items().forEach(item -> result.add(item.text()));
        if (schema.get("nullable").is("true")) {
            result.add("null");
        }
        if (result.contains("number")) {
            result.remove("integer");
        }
        return result;
    }
}
