package ru.akvine.zond.rules;

import ru.akvine.zond.config.RuleSettings;

/**
 * Результат зависит только от пути, содержимого одного файла и порогов.
 * Сюда нельзя относить правила с разрешением типов или метааннотаций по проекту.
 */
public abstract class SyntaxRule extends AbstractRule {
    public record Key(Class<?> rule, RuleSettings settings) {}

    public final Key key() {
        return new Key(getClass(), settings());
    }
}
