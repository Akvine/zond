package ru.akvine.zond.rules.support.identifiers;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

/** Контракты java.util.UUID. Неизвестная версия сама по себе не является ошибкой. */
public final class UuidChecks {
    public enum Kind {
        ACCESS, PARSE, COMPARE, CONVERSION, RANGE, UNIT
    }

    private UuidChecks() {
    }

    public static void inspect(Review scan, Kind kind) {
        switch (kind) {
            case ACCESS -> scan.calls("timestamp", "node", "clockSequence").forEach(call -> temporal(scan, call));
            case PARSE -> scan.calls("fromString").forEach(call -> parse(scan, call));
            case COMPARE -> scan.calls("version", "variant").forEach(call -> compare(scan, call));
            case CONVERSION -> scan.calls("ofEpochMilli", "ofEpochSecond").forEach(call -> UuidTime.conversion(scan, call));
            case RANGE, UNIT -> scan.calls("ofEpochMillis").forEach(call -> UuidTime.epoch(scan, call, kind == Kind.RANGE));
        }
    }

    private static void temporal(Review scan, MethodCallExpr call) {
        if (call.getScope().isEmpty() || !call.getArguments().isEmpty()) {
            return;
        }
        Expression id = call.getScope().get();
        UuidOrigin origin = UuidSources.resolve(id);
        if (!origin.identifier() || origin.version() == 1
                || origin.version() < 0 && !UuidBranches.proven(call, id, false)
                || UuidBranches.proven(call, id, true)
                || UuidBranches.caught(call, "UnsupportedOperationException") || skipped(call)) {
            return;
        }
        String version = origin.version() >= 0 ? "UUID версии " + origin.version() : "UUID в этой ветке";
        scan.reportAt(call.getName(), version + " не поддерживает " + call.getNameAsString()
                + "(). Метод требует UUIDv1 и выбросит UnsupportedOperationException.");
    }

    private static void parse(Review scan, MethodCallExpr call) {
        if (call.getArguments().size() != 1 || !JavaApiTypes.staticOwner(call, UuidSources.JDK)) {
            return;
        }
        Expression argument = call.getArgument(0);
        String text = UuidSources.string(argument);
        boolean invalid = text == null ? removedSeparators(argument) : UuidSources.parseLiteral(text) == null;
        if (invalid && !UuidBranches.caught(call, "IllegalArgumentException") && !skipped(call)) {
            scan.reportAt(call.getName(), "UUID.fromString не может разобрать эту строку. "
                    + "Проверьте шестнадцатеричные группы и дефисы между ними.");
        }
    }

    private static boolean removedSeparators(Expression argument) {
        if (!(UuidSources.dereference(argument) instanceof MethodCallExpr replace)
                || !replace.getNameAsString().equals("replace") && !replace.getNameAsString().equals("replaceAll")
                || replace.getArguments().size() != 2 || replace.getScope().isEmpty()
                || !"-".equals(UuidSources.string(replace.getArgument(0)))
                || !"".equals(UuidSources.string(replace.getArgument(1)))) {
            return false;
        }
        return UuidSources.dereference(replace.getScope().get()) instanceof MethodCallExpr format
                && format.getNameAsString().equals("toString") && format.getArguments().isEmpty()
                && format.getScope().isPresent() && UuidSources.resolve(format.getScope().get()).identifier();
    }

    private static void compare(Review scan, MethodCallExpr call) {
        UuidBranches.Comparison check = UuidBranches.comparison(call);
        if (check == null) {
            return;
        }
        UuidOrigin id = UuidSources.resolve(check.receiver());
        if (!id.identifier()) {
            return;
        }
        int known = check.version() ? id.version() : id.variant();
        long value = check.value();
        boolean outside = check.version() ? value < 0 || value > 15 : value != 0 && value != 2 && value != 6 && value != 7;
        if (!outside && (known < 0 || known == value) || UuidBranches.controlsTimeAccess(check) || skipped(call)) {
            return;
        }
        String domain = check.version() ? "0–15" : "0, 2, 6, 7";
        String actual = known < 0 ? "допустимы " + domain : "значение равно " + known;
        scan.reportAt(call.getName(), "Для " + call.getNameAsString() + "() этого UUID " + actual
                + ". Сравнение всегда возвращает " + !check.equal() + ".");
    }

    private static boolean skipped(MethodCallExpr call) {
        return TestClasses.isInside(call) || Nodes.enclosingCallable(call)
                .filter(method -> ConstantValues.isUnreachable(call, method)).isPresent();
    }
}
