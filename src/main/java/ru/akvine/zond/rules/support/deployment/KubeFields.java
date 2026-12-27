package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;

import java.util.OptionalLong;
import java.util.regex.Pattern;

/** Общие ограничения типизированных полей Kubernetes. Кавычки значимы для IntOrString. */
public final class KubeFields {
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern INTEGER = Pattern.compile("[+-]?[0-9]{1,19}");

    private KubeFields() {
    }

    public static boolean present(YamlNode node) {
        return node.exists() && node.scalarType() != YamlNode.ScalarType.NULL;
    }

    public static boolean dynamic(YamlNode node) {
        String value = node.text();
        return value.contains("$") || value.contains("{{") || value.contains("@") || value.contains("<<");
    }

    public static OptionalLong integer(YamlNode node) {
        if (node.scalarType() != YamlNode.ScalarType.NUMBER || !INTEGER.matcher(node.text()).matches()) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(node.text()));
        } catch (NumberFormatException overflow) {
            return OptionalLong.empty();
        }
    }

    public static boolean portNumber(YamlNode port) {
        long number = integer(port).orElse(-1);
        return number > 0 && number <= 65_535;
    }

    public static boolean portName(YamlNode port) {
        String name = port.text();
        return port.scalarType() == YamlNode.ScalarType.STRING && name.length() <= 15
                && NAME.matcher(name).matches() && name.chars().anyMatch(Character::isLetter);
    }

    public static OptionalLong port(YamlNode container, YamlNode port) {
        if (portNumber(port)) {
            return integer(port);
        }
        if (!portName(port)) {
            return OptionalLong.empty();
        }
        for (YamlNode entry : container.get("ports").items()) {
            if (entry.get("name").text().equals(port.text())) {
                return integer(entry.get("containerPort"));
            }
        }
        return OptionalLong.empty();
    }
}
