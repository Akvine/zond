package ru.akvine.zond.rules.support.protobuf;

import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.protobuf.ProtoDocument.Member;
import ru.akvine.zond.rules.support.protobuf.ProtoDocument.Schema;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Вывод о несовместимости требует предыдущей схемы с тем же файлом, пакетом и путём типа. */
public final class ProtoCompatibility {
    public enum Kind {
        REMOVAL, NUMBER, TYPE, DOMAIN, MERGE, REQUIRED, PRESENCE
    }

    public record Finding(Kind kind, Path file, int line, String message) {
    }

    private final List<Finding> findings = new ArrayList<>();

    private ProtoCompatibility(List<ProtoDocument> files, ProtoBaseline baseline) {
        for (ProtoDocument document : files) {
            baseline.before(document.file())
                    .filter(previous -> previous.namespace().equals(document.namespace()))
                    .ifPresent(previous -> compare(document, previous));
        }
    }

    public static void inspect(Review scan, Kind kind) {
        List<ProtoDocument> files = ProtoIndex.files(scan.context());
        if (files.isEmpty()) {
            return;
        }
        ProtoBaseline baseline = ProtoBaseline.of(scan.context());
        ProtoCompatibility changes = scan.context().indexes().module(ProtoCompatibility.class,
                () -> new ProtoCompatibility(files, baseline));
        for (Finding finding : changes.findings) {
            if (finding.kind() == kind) {
                scan.report(finding.file(), finding.line(), finding.message());
            }
        }
    }

    private void compare(ProtoDocument current, ProtoDocument previous) {
        Map<String, Schema> history = new HashMap<>();
        for (Schema schema : previous.schemas()) {
            if (history.put(schema.name(), schema) != null) {
                return;
            }
        }
        for (Schema schema : current.schemas()) {
            Schema old = history.get(schema.name());
            if (old != null && schema.enumeration() == old.enumeration()) {
                compareMembers(current, old, schema);
            }
        }
    }

    private void compareMembers(ProtoDocument file, Schema old, Schema current) {
        Map<Long, Member> tags = new HashMap<>();
        Map<String, Member> names = new HashMap<>();
        for (Member member : current.members()) {
            if (names.put(member.name(), member) != null) {
                return;
            }
            if (tags.put(member.number(), member) != null && !(current.enumeration() && current.allowAlias())) {
                return;
            }
        }
        Map<String, Member> first = new HashMap<>();
        Set<String> merged = new HashSet<>();
        for (Member before : old.members()) {
            Member named = names.get(before.name());
            Member tagged = tags.get(before.number());
            String path = current.name() + "." + before.name();
            if (named != null && named.number() != before.number()) {
                findings.add(new Finding(Kind.NUMBER, file.file(), named.line(), path
                        + " в точке ответвления имело номер " + before.number() + ", сейчас " + named.number()
                        + ". Сохраните прежний номер для чтения старых сообщений"));
            } else if (tagged == null) {
                removed(file, current, before, path);
            } else if (!current.enumeration()) {
                field(file, current.name(), before, tagged);
                if (tagged.label().startsWith("oneof:")) {
                    checkGroup(file, current, before, tagged, first, merged);
                }
            }
        }
        if (!current.enumeration() && file.syntax().equals("proto2")) {
            additions(file, old, current);
        }
    }

    private void field(ProtoDocument file, String name, Member before, Member after) {
        ProtoConversion.Change change = ProtoConversion.compare(before, after, file.syntax());
        if (change == ProtoConversion.Change.SAFE) {
            return;
        }
        String transition = "В " + name + " тег " + before.number() + " в точке ответвления имел формат "
                + format(before) + ", теперь " + format(after) + ". ";
        switch (change) {
            case INCOMPATIBLE -> findings.add(new Finding(Kind.TYPE, file.file(), after.line(), transition
                    + "Для нового формата используйте свободный номер"));
            case RANGE -> findings.add(new Finding(Kind.DOMAIN, file.file(), after.line(), transition
                    + "Часть прежних значений прочитается иначе. Проверьте диапазон до перехода"));
            case UTF8 -> findings.add(new Finding(Kind.DOMAIN, file.file(), after.line(), transition
                    + "Проверьте, что прежние байты содержат корректный текст UTF-8"));
            case PRESENCE -> findings.add(new Finding(Kind.PRESENCE, file.file(), after.line(), transition
                    + "Явное значение по умолчанию станет неотличимо от отсутствия. Для сохранения признака используйте optional"));
            default -> { }
        }
    }

    private void checkGroup(ProtoDocument file, Schema schema, Member before, Member after,
                            Map<String, Member> first, Set<String> merged) {
        String group = after.label();
        Member other = first.putIfAbsent(group, before);
        if (other == null || before.label().startsWith("oneof:") && other.label().equals(before.label())
                || !merged.add(group)) {
            return;
        }
        findings.add(new Finding(Kind.MERGE, file.file(), after.line(), "В " + schema.name() + " поля "
                + other.name() + " и " + before.name() + " могли приходить вместе. После объединения в oneof "
                + group.substring("oneof:".length()) + " сохранится только последнее из них"));
    }

    private void additions(ProtoDocument file, Schema old, Schema current) {
        Set<Long> tags = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (Member member : old.members()) {
            tags.add(member.number());
            names.add(member.name());
        }
        for (Member member : current.members()) {
            if (member.label().equals("required") && !tags.contains(member.number()) && !names.contains(member.name())) {
                findings.add(new Finding(Kind.REQUIRED, file.file(), member.line(), "В " + current.name()
                        + " появилось обязательное поле " + member.name() + ". Старые сообщения не заполняют его."
                        + " Для совместимого обновления используйте optional"));
            }
        }
    }

    private void removed(ProtoDocument file, Schema current, Member before, String path) {
        boolean name = current.names().contains(before.name());
        boolean tag = current.reserved(before.number());
        if (name && tag) {
            return;
        }
        String missing = name ? "номер " + before.number()
                : tag ? "имя " + before.name() : "номер " + before.number() + " и имя " + before.name();
        findings.add(new Finding(Kind.REMOVAL, file.file(), current.line(), path
                + " существовало в точке ответвления. Добавьте в reserved " + missing
                + ", чтобы не использовать прежний идентификатор повторно"));
    }

    private static String format(Member member) {
        return member.label().isEmpty() ? member.type() : member.label() + " " + member.type();
    }
}
