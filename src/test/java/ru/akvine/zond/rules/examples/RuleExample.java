package ru.akvine.zond.rules.examples;

import java.util.Map;
import java.util.Objects;

/** Два варианта одного проекта. В первом ожидается срабатывание выбранного правила, во втором — нет. */
public record RuleExample(int number, Map<String, String> before, Map<String, String> after) {
    private static final String SOURCE = "src/main/java/shop/Example.java";

    public RuleExample {
        before = Map.copyOf(before);
        after = Map.copyOf(after);
        if (number < 1 || before.isEmpty() || after.isEmpty() || before.equals(after)) {
            throw new IllegalArgumentException("Для jr:" + number + " нужны два разных непустых примера");
        }
    }

    public String code() {
        return "jr:" + number;
    }

    public static RuleExample pair(int number, String original, String corrected) {
        return file(number, SOURCE, original, corrected);
    }

    public static RuleExample file(int number, String path, String original, String corrected) {
        return new RuleExample(number, Map.of(path, original), Map.of(path, corrected));
    }

    public static RuleExample change(int number, String original, String fragment, String corrected) {
        if (fragment.isEmpty() || !original.contains(fragment)) {
            throw new IllegalArgumentException("Не найден заменяемый фрагмент для jr:" + number);
        }
        return pair(number, original, original.replace(fragment, corrected));
    }

    public static RuleExample method(int number, String declaration, String original, String corrected) {
        String signature = "class Example { public " + Objects.requireNonNull(declaration) + " {\n";
        return pair(number, signature + original + "\n} }", signature + corrected + "\n} }");
    }

    public static RuleExample members(int number, String original, String corrected) {
        return pair(number, "class Example {\n" + original + "\n}", "class Example {\n" + corrected + "\n}");
    }
}
