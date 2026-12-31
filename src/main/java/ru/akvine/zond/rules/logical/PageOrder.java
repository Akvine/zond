package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.performance.PageOffset;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.PageRequestCall;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** PageRequest неизменяем. Сортировка и номер принадлежат конкретному результату withSort, withPage или next. */
public final class PageOrder {
    private static final Set<String> STAGES = Set.of("next", "previousOrFirst", "first", "withSort", "withPage");
    private static final String SORT = "org.springframework.data.domain.Sort";
    private int remaining = 128;

    public enum Sort {
        NONE, DEFINED, UNKNOWN
    }

    public record Selection(Node origin, Integer number, Sort sort) {
        public boolean unsorted() {
            return sort == Sort.NONE && (number == null || number > 0);
        }
    }

    public List<Selection> resolve(InvocationFrame.Value value) {
        if (--remaining < 0) {
            return List.of();
        }
        Expression input = value.input();
        if (input instanceof MethodCallExpr call) {
            PageRequestCall request = PageRequestCall.of(call);
            if (request != null) {
                Integer number = request.number() == null ? Integer.valueOf(0) : value.frame().numbers().integer(request.number());
                Integer size = value.frame().numbers().integer(request.size());
                if (size != null && size <= 0) {
                    return List.of();
                }
                Sort sort = call.getArguments().size() < 3 ? Sort.NONE : call.getArguments().size() == 4
                        ? Sort.DEFINED : sort(value.nested(call.getArgument(2)));
                return List.of(new Selection(call, number, sort));
            }
            if (STAGES.contains(call.getNameAsString()) && call.getScope().isPresent()) {
                List<Selection> results = new ArrayList<>();
                for (Selection previous : resolve(value.nested(call.getScope().get()))) {
                    Selection changed = change(value, call, previous);
                    if (changed != null) {
                        results.add(changed);
                    }
                }
                return results;
            }
        }
        List<Selection> result = new ArrayList<>();
        for (InvocationFrame.Value source : value.sources()) {
            result.addAll(resolve(source));
        }
        if (result.isEmpty() && input.isNameExpr()
                && LocalTypes.findDeclaration(input).orElse(null) instanceof Parameter parameter
                && PageOffset.handler(parameter)) {
            return List.of(new Selection(parameter, null, Sort.UNKNOWN));
        }
        return result;
    }

    public Selection change(InvocationFrame.Value value, MethodCallExpr call, Selection before) {
        Integer number = before.number();
        Sort sort = before.sort();
        switch (call.getNameAsString()) {
            case "first" -> number = 0;
            case "next" -> {
                if (number != null) {
                    number++;
                }
            }
            case "previousOrFirst" -> {
                if (number != null) {
                    number = Math.max(0, number - 1);
                }
            }
            case "withPage" -> {
                if (call.getArguments().size() != 1) {
                    return null;
                }
                number = value.frame().numbers().integer(call.getArgument(0));
            }
            case "withSort" -> {
                if (call.getArguments().isEmpty()) {
                    return null;
                }
                sort = call.getArguments().size() > 1 ? Sort.DEFINED : sort(value.nested(call.getArgument(0)));
            }
            default -> {
                return null;
            }
        }
        Node origin = before.origin() instanceof Parameter ? before.origin() : call;
        return new Selection(origin, number, sort);
    }

    public Sort sort(InvocationFrame.Value value) {
        if (--remaining < 0) {
            return Sort.UNKNOWN;
        }
        if (value.input() instanceof MethodCallExpr call) {
            String method = call.getNameAsString();
            if ((method.equals("by") || method.equals("unsorted")) && LibrarySymbols.on(call, SORT)) {
                if (method.equals("unsorted")) {
                    return Sort.NONE;
                }
                return call.getArguments().size() == 1 && emptyList(call.getArgument(0)) ? Sort.NONE : Sort.DEFINED;
            }
            if (call.getScope().isPresent()) {
                if (method.equals("descending") || method.equals("ascending") || method.equals("reverse")) {
                    return sort(value.nested(call.getScope().get()));
                }
                if (method.equals("and") && call.getArguments().size() == 1) {
                    Sort base = sort(value.nested(call.getScope().get()));
                    Sort appended = sort(value.nested(call.getArgument(0)));
                    if (base == Sort.DEFINED || appended == Sort.DEFINED) {
                        return Sort.DEFINED;
                    }
                    return base == appended ? base : Sort.UNKNOWN;
                }
            }
        }
        Sort found = null;
        for (InvocationFrame.Value source : value.sources()) {
            Sort branch = sort(source);
            if (found != null && found != branch) {
                return Sort.UNKNOWN;
            }
            found = branch;
        }
        return found == null ? Sort.UNKNOWN : found;
    }

    public static boolean emptyList(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (!(value instanceof MethodCallExpr method) || !method.getArguments().isEmpty()) {
            return false;
        }
        return method.getNameAsString().equals("of") && LibrarySymbols.on(method, "java.util.List")
                || method.getNameAsString().equals("emptyList") && LibrarySymbols.on(method, "java.util.Collections");
    }
}
