package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Время preStop входит в общий срок завершения пода. Неизвестные команды не интерпретируются. */
public record TerminationWindow(YamlNode grace, BigDecimal seconds, BigDecimal delay, YamlNode hook) {
    private static final Pattern DURATION = Pattern.compile("(\\d{1,12}(?:\\.\\d{1,9})?)([smh]?)");

    public static Optional<TerminationWindow> of(YamlNode spec, YamlNode container) {
        YamlNode grace = spec.get("terminationGracePeriodSeconds");
        long seconds = KubeFields.present(grace) ? KubeFields.integer(grace).orElse(-1) : 30;
        if (seconds < 0) {
            return Optional.empty();
        }
        YamlNode hook = container.get("lifecycle").get("preStop");
        BigDecimal delay = delay(hook);
        return Optional.of(new TerminationWindow(grace.exists() ? grace : spec, BigDecimal.valueOf(seconds), delay, hook));
    }

    public BigDecimal remainingMillis() {
        return seconds.subtract(delay).max(BigDecimal.ZERO).movePointRight(3);
    }

    public boolean exhausted() {
        return delay.signum() > 0 && delay.compareTo(seconds) >= 0;
    }

    private static BigDecimal delay(YamlNode hook) {
        YamlNode sleep = hook.get("sleep");
        if (KubeFields.present(sleep)) {
            long seconds = KubeFields.integer(sleep.get("seconds")).orElse(0);
            return BigDecimal.valueOf(Math.max(0, seconds));
        }
        List<Word> command = hook.get("exec").get("command").items().stream()
                .map(item -> new Word(item.text(), item.line()))
                .toList();
        List<Word> words = LaunchWords.command(command, Map.of(), true);
        if (words.size() != 2 || !words.getFirst().basename().equals("sleep")) {
            return BigDecimal.ZERO;
        }
        Matcher value = DURATION.matcher(words.getLast().text());
        if (!value.matches()) {
            return BigDecimal.ZERO;
        }
        int factor = switch (value.group(2)) {
            case "m" -> 60;
            case "h" -> 3600;
            default -> 1;
        };
        return new BigDecimal(value.group(1)).multiply(BigDecimal.valueOf(factor));
    }
}
