package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.Sequence.Kind.*;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Модели конечных последовательностей JDK и Reactor. null означает недостаток данных. */
final class SequenceOps {
    private SequenceOps() {}

    public record Result(FlowValue scalar, Sequence sequence) {
        public static Result scalar(FlowValue value) {
            return new Result(value, null);
        }

        public static Result items(Sequence.Kind kind, List<FlowValue> items) {
            if (items.size() > Sequence.LIMIT) {
                return null;
            }
            return new Result(FlowValue.notNull("создана последовательность", null), new Sequence(kind, items));
        }
    }

    public interface Mapper {
        public Result apply(Expression fn, FlowValue item);
    }

    public static String text(FlowValue item) {
        return item != null && item.isNotNull() && item.origin() instanceof StringLiteralExpr literal
                ? literal.asString()
                : null;
    }

    public static FlowValue string(String value) {
        if (value.length() > 4096) {
            return FlowValue.unknown();
        }
        return FlowValue.notNull("известная строка", new StringLiteralExpr().setString(value));
    }

    public static FlowValue stringMethod(FlowValue receiver, Sequence variants, String name, List<FlowValue> args) {
        if (variants != null && variants.kind() == STRINGS) {
            FlowValue answer = null;
            for (FlowValue item : variants.values()) {
                FlowValue result = stringMethod(item, null, name, args);
                if (result == null) {
                    return null;
                }
                answer = answer == null ? result : answer.join(result);
            }
            return answer;
        }
        String s = text(receiver);
        if (s == null) {
            return null;
        }
        if (args.isEmpty()) {
            return switch (name) {
                case "length" -> number(s.length());
                case "isEmpty" -> bool(s.isEmpty());
                case "isBlank" -> bool(s.isBlank());
                case "trim" -> string(s.trim());
                case "strip" -> string(s.strip());
                case "stripLeading" -> string(s.stripLeading());
                case "stripTrailing" -> string(s.stripTrailing());
                default -> null;
            };
        }
        if (args.size() == 1) {
            FlowValue arg = args.getFirst();
            String needle = text(arg);
            if (needle != null) {
                return switch (name) {
                    case "indexOf" -> number(s.indexOf(needle));
                    case "lastIndexOf" -> number(s.lastIndexOf(needle));
                    case "contains" -> bool(s.contains(needle));
                    case "equalsIgnoreCase" -> bool(s.equalsIgnoreCase(needle));
                    case "concat" -> string(s + needle);
                    case "matches" -> matches(s, needle);
                    case "startsWith" -> bool(s.startsWith(needle));
                    case "endsWith" -> bool(s.endsWith(needle));
                    case "equals" -> bool(s.equals(needle));
                    default -> null;
                };
            }
            if (arg.isConstant() && !arg.range().wide()) {
                int i = (int) arg.min();
                if (name.equals("indexOf")) {
                    return number(s.indexOf(i));
                }
                if (name.equals("lastIndexOf")) {
                    return number(s.lastIndexOf(i));
                }
                if (name.equals("charAt") && i >= 0 && i < s.length()) {
                    return number(s.charAt(i));
                }
                if (name.equals("codePointAt") && i >= 0 && i < s.length()) {
                    return number(s.codePointAt(i));
                }
                if (name.equals("codePointBefore") && i > 0 && i <= s.length()) {
                    return number(s.codePointBefore(i));
                }
            }
        }
        if (name.equals("replace") && args.size() == 2) {
            String a = text(args.get(0)), b = text(args.get(1));
            if (a != null && b != null && !a.isEmpty() && (long) s.length() * (1 + b.length()) <= 4096) {
                return string(s.replace(a, b));
            }
        }
        if ((name.equals("substring") || name.equals("subSequence")) && args.size() <= 2
                && args.stream().allMatch(FlowValue::isConstant)) {
            long start = args.getFirst().min();
            long end = args.size() == 2 ? args.getLast().min() : s.length();
            if (start >= 0 && end <= s.length() && start <= end) {
                return string(s.substring((int) start, (int) end));
            }
        }
        return null;
    }

    private static FlowValue number(long n) {
        return FlowValue.number(n, n);
    }

    // Только один класс символов с простым квантификатором. Произвольный regex из проекта не выполняем.
    private static FlowValue matches(String value, String pattern) {
        if (pattern.length() > 40 || value.length() > 4096) {
            return null;
        }
        if (pattern.matches("[a-zA-Z0-9 _-]+")) {
            return bool(value.equals(pattern));
        }
        for (String token : java.util.List.of("[0-9]", "[a-z]", "[A-Z]", "[a-zA-Z]", "[a-zA-Z0-9]", "\\d", "\\w")) {
            if (!pattern.startsWith(token)) {
                continue;
            }
            String repeat = pattern.substring(token.length());
            if (java.util.Set.of("", "+", "*", "?").contains(repeat) || repeat.matches("\\{[0-9]{1,3}\\}")) {
                return bool(value.matches(pattern));
            }
        }
        return null;
    }

    private static FlowValue bool(boolean b) {
        return number(b ? 1 : 0);
    }

    public static Result factory(String scope, String method, List<FlowValue> args) {
        if (args.size() > Sequence.LIMIT) {
            return null;
        }
        if (method.equals("of") || method.equals("just") || method.equals("empty")) {
            return switch (scope) {
                case "List", "java.util.List" -> method.equals("of") ? Result.items(LIST, args) : null;
                case "Set", "java.util.Set" -> method.equals("of") ? Result.items(SET, args) : null;
                case "Optional", "java.util.Optional" -> Result.items(OPTIONAL, args);
                case "Stream", "java.util.stream.Stream" -> Result.items(STREAM, args);
                case "Mono", "reactor.core.publisher.Mono" -> Result.items(MONO, args);
                case "Flux", "reactor.core.publisher.Flux" -> Result.items(FLUX, args);
                default -> null;
            };
        }
        if (args.size() != 1) {
            return null;
        }
        if (method.equals("completedFuture")
                && (scope.equals("CompletableFuture") || scope.equals("java.util.concurrent.CompletableFuture"))) {
            return Result.items(FUTURE, args);
        }
        boolean optional =
                method.equals("ofNullable") && (scope.equals("Optional") || scope.equals("java.util.Optional"));
        boolean mono =
                method.equals("justOrEmpty") && (scope.equals("Mono") || scope.equals("reactor.core.publisher.Mono"));
        if (!optional && !mono) {
            return null;
        }
        FlowValue value = args.getFirst();
        if (!value.isNull() && !value.isNotNull()) {
            return null;
        }
        return Result.items(optional ? OPTIONAL : MONO, value.isNull() ? List.of() : args);
    }

    private static Result nullOrdering(List<FlowValue> items, Expression comparator) {
        if (!(Nodes.unwrap(comparator) instanceof MethodCallExpr factory)
                || !Set.of("nullsFirst", "nullsLast").contains(factory.getNameAsString())
                || !LibrarySymbols.qualified(factory, "java.util.Comparator")) {
            return null;
        }
        List<FlowValue> empty = new ArrayList<>();
        FlowValue joined = null;
        for (FlowValue item : items) {
            if (item.isNull()) {
                empty.add(item);
            } else if (item.isNotNull()) {
                joined = joined == null ? item : joined.join(item);
            } else {
                return null;
            }
        }
        // Порядок остальных элементов определяет переданный компаратор.
        List<FlowValue> sorted = new ArrayList<>();
        if (factory.getNameAsString().equals("nullsFirst")) {
            sorted.addAll(empty);
        }
        for (int position = empty.size(); position < items.size(); position++) {
            sorted.add(joined);
        }
        if (factory.getNameAsString().equals("nullsLast")) {
            sorted.addAll(empty);
        }
        return Result.items(STREAM, sorted);
    }

    public static Result call(Sequence source, MethodCallExpr call, List<FlowValue> args, Mapper mapper) {
        if (source == null || source.kind() == STRINGS) {
            return null;
        }
        String method = call.getNameAsString();
        List<FlowValue> values = source.values();
        int n = values.size();
        boolean unordered = source.kind() == UNORDERED_STREAM && n > 1;
        if (unordered && Set.of("findFirst", "toList", "skip", "limit").contains(method)) {
            return null;
        }
        if (args.isEmpty()) {
            return switch (method) {
                case "blockLast" -> source.kind() == FLUX
                        ? Result.scalar(n == 0 ? FlowValue.nullValue("пустой Flux", call) : values.getLast())
                        : null;
                case "hide", "cache" -> source.kind() == MONO || source.kind() == FLUX
                        ? Result.items(source.kind(), values)
                        : null;
                case "size" -> source.collection() ? Result.scalar(number(n)) : null;
                case "count" -> source.kind() == STREAM || source.kind() == UNORDERED_STREAM
                        ? Result.scalar(FlowValue.number(IntegralRange.constant(n, true)))
                        : null;
                case "isEmpty" -> source.optional() || source.collection() ? Result.scalar(bool(n == 0)) : null;
                case "isPresent" -> source.optional() ? Result.scalar(bool(n > 0)) : null;
                case "getLast" -> source.kind() == LIST && n > 0 ? Result.scalar(values.getLast()) : null;
                case "getAsInt", "getAsDouble", "getAsLong" -> source.kind() == PRIMITIVE_OPTIONAL && n > 0
                        ? Result.scalar(values.getFirst()) : null;
                case "get", "getFirst", "orElseThrow", "join", "block", "blockFirst" -> n > 0 && source.kind() != SET
                        ? Result.scalar(values.getFirst())
                        : source.kind() == MONO || source.kind() == FLUX
                                ? Result.scalar(FlowValue.nullValue("пустая последовательность", call))
                                : null;
                case "stream", "parallelStream" -> Result.items(source.unordered() ? UNORDERED_STREAM : STREAM, values);
                case "unordered" -> source.stream() ? Result.items(UNORDERED_STREAM, values) : null;
                case "sequential", "parallel" -> source.stream() ? Result.items(source.kind(), values) : null;
                case "reversed" -> source.kind() == LIST && call.getParentNode().orElse(null) instanceof MethodCallExpr
                        ? Result.items(LIST, values.reversed()) : null;
                case "toList" -> Result.items(LIST, values);
                case "findAny" -> source.stream() && n <= 1 ? Result.items(OPTIONAL, values) : null;
                case "findFirst" -> Result.items(OPTIONAL, n == 0 ? List.of() : List.of(values.getFirst()));
                case "iterator" -> source.collection() && (source.kind() == LIST || n <= 1)
                        && call.getParentNode().orElse(null) instanceof MethodCallExpr use
                        && use.getScope().orElse(null) == call && use.getNameAsString().equals("next")
                        ? Result.items(source.kind(), values) : null;
                case "next" -> source.collection()
                        ? n == 0 ? null : Result.scalar(values.getFirst())
                        : Result.items(MONO, n == 0 ? List.of() : List.of(values.getFirst()));
                default -> null;
            };
        }
        if (source.kind() == MONO || source.kind() == FLUX) {
            if (args.size() == 1
                    && method.equals("defaultIfEmpty")
                    && args.getFirst().isNotNull()) {
                return Result.items(source.kind(), n == 0 ? args : values);
            }
            if (args.size() == 1
                    && method.equals("thenReturn")
                    && args.getFirst().isNotNull()) {
                return Result.items(MONO, args);
            }
            if (Set.of("publishOn", "subscribeOn", "cache").contains(method)) {
                return Result.items(source.kind(), values);
            }
        }
        if (source.kind() == FUTURE
                && (method.equals("thenApplyAsync") || method.equals("thenComposeAsync"))
                && (args.size() == 1 || args.size() == 2)) {
            method = method.substring(0, method.length() - 5);
            args = args.subList(0, 1);
        }
        if (args.size() != 1) {
            return null;
        }
        FlowValue arg = args.getFirst();
        if (method.equals("get") && source.kind() == LIST && arg.isConstant() && arg.min() >= 0 && arg.min() < n) {
            return Result.scalar(values.get((int) arg.min()));
        }
        if (method.equals("orElse") && source.optional()) {
            return Result.scalar(n == 0 ? arg : values.getFirst());
        }
        if (Set.of("limit", "skip", "take").contains(method) && arg.isConstant() && arg.min() >= 0) {
            int k = (int) Math.min(n, arg.min());
            return Result.items(source.kind(), method.equals("skip") ? values.subList(k, n) : values.subList(0, k));
        }
        if (source.stream() && method.equals("sorted")) {
            return nullOrdering(values, call.getArgument(0));
        }
        if (source.stream() && Set.of("allMatch", "anyMatch", "noneMatch").contains(method)
                && call.getArgument(0).isMethodReferenceExpr()) {
            boolean all = method.equals("allMatch");
            boolean none = method.equals("noneMatch");
            for (FlowValue element : values) {
                Result test = mapper.apply(call.getArgument(0), element);
                if (test == null || !test.scalar().isConstant()) {
                    return null;
                }
                if (test.scalar().isConstant(all ? 0 : 1)) {
                    return Result.scalar(bool(!all && !none));
                }
            }
            return Result.scalar(bool(all || none));
        }
        if (!Set.of("map", "filter", "flatMap", "thenApply", "thenCompose").contains(method)) {
            return null;
        }
        List<FlowValue> next = new ArrayList<>();
        for (FlowValue element : values) {
            Result mapped = mapper.apply(call.getArgument(0), element);
            if (mapped == null) {
                return null;
            }
            if (method.equals("filter")) {
                if (!mapped.scalar().isConstant()) {
                    return null;
                }
                if (mapped.scalar().isConstant(1)) {
                    next.add(element);
                }
            } else if (method.equals("flatMap") || method.equals("thenCompose")) {
                if (mapped.sequence() == null) {
                    return null;
                }
                next.addAll(mapped.sequence().values());
            } else if (source.kind() == OPTIONAL && mapped.scalar().isNull()) {
                return Result.items(OPTIONAL, List.of());
            } else {
                if (source.kind() == OPTIONAL && !mapped.scalar().isNotNull()) {
                    return null;
                }
                if (mapped.scalar().isNull() && (source.kind() == MONO || source.kind() == FLUX)) {
                    return null;
                }
                next.add(mapped.scalar());
            }
            if (next.size() > Sequence.LIMIT) {
                return null;
            }
        }
        return Result.items(source.kind(), next);
    }
}
