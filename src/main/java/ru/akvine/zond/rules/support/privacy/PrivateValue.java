package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation.Step;
import ru.akvine.zond.rules.support.privacy.PersonalData.Category;

import java.util.ArrayList;
import java.util.List;

/** Сводка без текста значения. Известно безопасный результат не наследует подозрительное имя переменной. */
public record PrivateValue(Proof credential, Proof personal, boolean safe, Proof authorization) {
    public PrivateValue(Proof credential, Proof personal, boolean safe) {
        this(credential, personal, safe, null);
    }

    /** Заголовок остаётся секретом и при отдельном запуске общей проверки. */
    public Proof secret() {
        return credential != null ? credential : authorization;
    }
    public static final PrivateValue UNKNOWN = new PrivateValue(null, null, false);
    public static final PrivateValue SAFE = new PrivateValue(null, null, true);

    public enum Origin {
        SHORT_EMAIL("Маска сохраняет первую букву и домен. Если имя состоит из одного символа, адрес восстанавливается полностью"),
        NAME("Имя поля, параметра или метода указывает на чувствительные данные"),
        KEY("Значение прочитано по ключу с чувствительными данными"),
        LABEL("Назначение значения видно из подписи в сообщении"),
        ANNOTATION("Аннотация связывает параметр с чувствительными данными"),
        CONFIGURATION("Настройка приложения передаёт чувствительное значение через подстановку или привязку"),
        LITERAL("В сообщении есть открытое значение"),
        MODEL("Строковое представление объекта включает чувствительное поле"),
        CONTAINER("В контейнер записано чувствительное значение"),
        OTHER_USE("В другом месте проекта это чтение принимают за секрет");

        private final String explanation;

        private Origin(String explanation) {
            this.explanation = explanation;
        }

        public String explanation() {
            return explanation;
        }
    }

    public record Proof(String category, Origin origin, Confidence confidence, boolean oneTime, boolean conditional,
                        boolean propagated, List<Step> path) {
        public Proof(String category, Origin origin, Confidence confidence, boolean oneTime, boolean conditional,
                     boolean propagated) {
            this(category, origin, confidence, oneTime, conditional, propagated, List.of());
        }

        public Proof indirect(boolean branch) {
            Confidence level = branch && confidence == Confidence.CONFIRMED ? Confidence.PROBABLE : confidence;
            return new Proof(category, origin, level, oneTime, conditional || branch, true, path);
        }

        public Proof tentative() {
            return new Proof(category, origin, Confidence.SUSPICION, oneTime, true, true, path);
        }

        public Proof step(Step next) {
            if (path.size() >= 10 || !path.isEmpty() && path.getLast().equals(next)) {
                return this;
            }
            List<Step> steps = new ArrayList<>(path);
            steps.add(next);
            return new Proof(category, origin, confidence, oneTime, conditional, propagated, List.copyOf(steps));
        }

        public String explanation() {
            String message = origin.explanation() + ".";
            if (conditional) {
                return message + " Значение достигает этого места на одном из возможных путей.";
            }
            if (propagated) {
                return message + " Значение передаётся через промежуточное выражение.";
            }
            return message;
        }
    }

    public static PrivateValue credential(Origin origin, Confidence confidence) {
        return new PrivateValue(new Proof("секретное значение", origin, confidence, false, false, false), null, false);
    }

    public static PrivateValue authorization(Origin origin) {
        Proof proof = new Proof("заголовок авторизации", origin, Confidence.PROBABLE, false, false, false);
        return new PrivateValue(null, null, false, proof);
    }

    public static PrivateValue otp(Origin origin) {
        return new PrivateValue(new Proof("одноразовый код", origin, Confidence.PROBABLE, true, false, false), null, false);
    }

    public static PrivateValue data(Category type, Origin origin, Confidence confidence) {
        if (type == Category.TAX_ID && origin != Origin.LITERAL) {
            return new PrivateValue(null, new Proof("ИНН неизвестного типа", origin, Confidence.SUSPICION,
                    false, false, false), false);
        }
        Confidence effective = type == Category.FULL_NAME || type == Category.RESIDENCE
                ? Confidence.SUSPICION : confidence;
        Proof proof = new Proof(type.label(), origin, effective, false, false, false);
        if (type == Category.CARD || type == Category.CVV) {
            return new PrivateValue(proof, null, false);
        }
        return new PrivateValue(null, proof, false);
    }

    public boolean disclosed() {
        return credential != null || personal != null || authorization != null;
    }

    public PrivateValue step(Step next) {
        if (next == null || !disclosed()) {
            return this;
        }
        return new PrivateValue(credential == null ? null : credential.step(next),
                personal == null ? null : personal.step(next), false,
                authorization == null ? null : authorization.step(next));
    }

    public PrivateValue indirect(boolean branch) {
        if (!disclosed()) {
            return this;
        }
        return new PrivateValue(credential == null ? null : credential.indirect(branch),
                personal == null ? null : personal.indirect(branch), false,
                authorization == null ? null : authorization.indirect(branch));
    }

    public PrivateValue tentative() {
        if (!disclosed()) {
            return this;
        }
        return new PrivateValue(credential == null ? null : credential.tentative(),
                personal == null ? null : personal.tentative(), false,
                authorization == null ? null : authorization.tentative());
    }

    /** Каждую группу выводим один раз, в ближайшей точке, где её уже можно обосновать. */
    public PrivateValue additionalTo(PrivateValue known) {
        return new PrivateValue(known.credential() == null ? credential : null,
                known.personal() == null ? personal : null, false,
                known.authorization() == null ? authorization : null);
    }

    public PrivateValue or(PrivateValue other) {
        if (!disclosed() && !other.disclosed()) {
            return safe && other.safe ? SAFE : UNKNOWN;
        }
        return new PrivateValue(stronger(credential, other.credential), stronger(personal, other.personal), false,
                stronger(authorization, other.authorization));
    }

    public static Proof stronger(Proof left, Proof right) {
        if (left == null || right != null && (right.confidence().ordinal() < left.confidence().ordinal()
                || right.confidence() == left.confidence() && left.conditional() && !right.conditional())) {
            return right;
        }
        return left;
    }
}
