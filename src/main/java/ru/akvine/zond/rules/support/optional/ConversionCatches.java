package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.exceptions.NumberParsers;
import ru.akvine.zond.rules.exceptions.NumericText;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.text.CharacterTests;
import ru.akvine.zond.rules.support.time.KnownDateFormats;
import ru.akvine.zond.rules.support.time.TemporalContracts;
import ru.akvine.zond.rules.support.time.TemporalTypes;

/** Снимает путь через catch только для полностью проверенного преобразования известной строки. */
public final class ConversionCatches {
    private ConversionCatches() {
    }

    public static boolean impossible(ReturnStmt result, Node owner, CallFrame frame) {
        for (Node node = result; node != null && node != owner; node = node.getParentNode().orElse(null)) {
            if (node instanceof CatchClause clause && clause.getParentNode().orElse(null) instanceof TryStmt attempt
                    && knownException(clause.getParameter().getType()) && safe(attempt, frame)) {
                return true;
            }
        }
        return false;
    }

    public static boolean knownException(Type type) {
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream().allMatch(ConversionCatches::knownException);
        }
        return LibraryTypes.isType(type, "java.lang.NumberFormatException")
                || LibraryTypes.isType(type, "java.time.format.DateTimeParseException");
    }

    public static boolean safe(TryStmt attempt, CallFrame frame) {
        return attempt.getResources().isEmpty() && new CheckedBody().safe(attempt.getTryBlock(), frame, 0);
    }

    /** Проверяет также закрытые вспомогательные методы. Неизвестный вызов оставляет путь в catch. */
    public static final class CheckedBody {
        private static final int MAX_DEPTH = 5;
        private int remaining = 96;

        public boolean safe(Node body, CallFrame frame, int depth) {
            if (depth >= MAX_DEPTH || body.findFirst(TryStmt.class).isPresent()
                    || body.findFirst(MethodReferenceExpr.class, reference ->
                    !(reference.getParentNode().orElse(null) instanceof MethodCallExpr call)
                            || !call.getNameAsString().equals("allMatch") || CharacterTests.all(call, frame.facts()).isEmpty()).isPresent()
                    || body.findFirst(ThrowStmt.class, statement -> frame.facts().reachable(statement, body)).isPresent()
                    || body.findFirst(ObjectCreationExpr.class, creation -> frame.facts().reachable(creation, body)).isPresent()) {
                return false;
            }
            for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
                if (--remaining < 0) {
                    return false;
                }
                if (!frame.facts().reachable(call, body) || harmless(call, frame) || valid(call, frame)) {
                    continue;
                }
                MethodDeclaration target = CallFrame.target(call);
                if (target == null || target.getBody().isEmpty()
                        || !safe(target.getBody().get(), frame.enter(call, target), depth + 1)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Известные операции, которые сами не выбрасывают ошибки разбора. Их аргументы проверяются отдельно. */
    public static boolean harmless(MethodCallExpr call, CallFrame frame) {
        Expression receiver = call.getScope().orElse(null);
        return switch (call.getNameAsString()) {
            case "of" -> OptionalResults.factory(call) || LibrarySymbols.on(call, "java.time.LocalDate")
                    || LibrarySymbols.on(call, "java.time.LocalDateTime") || LibrarySymbols.on(call, "java.time.LocalTime");
            case "ofNullable" -> LibrarySymbols.on(call, "java.util.Optional");
            case "ofSeconds", "ofMillis", "ofMinutes", "ofHours", "ofDays" -> LibrarySymbols.on(call, "java.time.Duration");
            case "between" -> LibrarySymbols.on(call, "java.time.Duration") && call.getArguments().size() == 2
                    && call.getArguments().stream().allMatch(value -> instant(value, frame));
            case "instant" -> receiver != null && knownClock(receiver, frame, 0);
            case "isNegative" -> receiver != null && TemporalTypes.is(receiver, "java.time.Duration");
            case "toInstant" -> receiver != null && (TemporalTypes.is(receiver, "java.time.LocalDateTime")
                    || TemporalTypes.is(receiver, "java.time.OffsetDateTime") || TemporalTypes.is(receiver, "java.time.ZonedDateTime"));
            case "strip", "trim" -> frame.facts().text(call) != null;
            case "isEmpty", "isBlank", "startsWith", "endsWith", "contains", "equals", "equalsIgnoreCase", "allMatch" ->
                    frame.facts().predicate(call).isPresent();
            case "chars", "codePoints" -> receiver != null && frame.facts().text(receiver) != null;
            case "ofPattern", "withResolverStyle", "withLocale", "withZone" -> KnownDateFormats.resolve(call) != null;
            default -> false;
        };
    }

    public static boolean instant(Expression input, CallFrame frame) {
        Expression value = Nodes.unwrap(input);
        return TemporalTypes.is(value, "java.time.Instant") || value instanceof MethodCallExpr call
                && (call.getNameAsString().equals("instant") || call.getNameAsString().equals("toInstant"))
                && harmless(call, frame);
    }

    public static boolean knownClock(Expression input, CallFrame frame, int depth) {
        if (depth >= 8) {
            return false;
        }
        Expression current = LocalTypes.initialExpression(input);
        if (current instanceof MethodCallExpr call) {
            return LibrarySymbols.on(call, "java.time.Clock") && switch (call.getNameAsString()) {
                case "fixed", "systemUTC", "systemDefaultZone" -> true;
                default -> false;
            };
        }
        if (LocalTypes.findDeclaration(current).orElse(null) instanceof Parameter parameter) {
            Expression argument = frame.argument(parameter);
            return argument != null && !ConstantValues.isReassigned(parameter)
                    && knownClock(argument, frame.outer(), depth + 1);
        }
        Expression initial = ConstantDeclarations.variable(current).filter(ConstantDeclarations::stable)
                .flatMap(VariableDeclarator::getInitializer).orElse(null);
        return initial != null && knownClock(initial, frame, depth + 1);
    }

    public static boolean valid(MethodCallExpr call, CallFrame frame) {
        if (call.getArguments().isEmpty()) {
            return false;
        }
        String text = frame.facts().text(call.getArgument(0));
        if (text == null || text.length() > 256) {
            return false;
        }
        if (NumberParsers.matches(call)) {
            return NumericText.checkAlternative(call, text) == NumericText.Result.VALID;
        }
        if (!call.getNameAsString().equals("parse")) {
            return false;
        }
        String type = TemporalTypes.factoryType(call);
        return switch (call.getArguments().size()) {
            case 1 -> TemporalContracts.validIso(type, text);
            case 2 -> TemporalContracts.formatted(type, text, call.getArgument(1)).orElse(false);
            default -> false;
        };
    }
}
