package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Выбирает единственную применимую перегрузку по форме вызова и известному типу исключения. */
public final class ConstructorSelection {
    private ConstructorSelection() {
    }

    public static Optional<ConstructorDeclaration> choose(List<ConstructorDeclaration> candidates, List<Expression> args) {
        List<ConstructorDeclaration> matches = candidates.stream()
                .filter(constructor -> ReturnContracts.accepts(constructor, args.size())).toList();
        if (matches.isEmpty() || matches.stream().flatMap(c -> c.getParameters().stream()).anyMatch(Parameter::isVarArgs)) {
            return Optional.empty();
        }
        if (matches.size() == 1) {
            return Optional.of(matches.getFirst());
        }
        List<List<String>> types = new ArrayList<>();
        for (Expression argument : args) {
            String actual = LocalTypes.typeOf(argument).orElse("");
            if (actual.isEmpty() || actual.equals("var") || argument.isNullLiteralExpr()) {
                return Optional.empty();
            }
            types.add(ExceptionHierarchy.of(argument, actual));
        }
        List<ConstructorDeclaration> compatible = matches.stream()
                .filter(candidate -> applicable(candidate, types)).toList();
        List<ConstructorDeclaration> best = compatible.stream()
                .filter(candidate -> compatible.stream()
                        .noneMatch(other -> other != candidate && moreSpecific(other, candidate, types)))
                .toList();
        return best.size() == 1 ? Optional.of(best.getFirst()) : Optional.empty();
    }

    private static boolean applicable(ConstructorDeclaration candidate, List<List<String>> types) {
        for (int i = 0; i < types.size(); i++) {
            if (distance(candidate.getParameter(i), types.get(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean moreSpecific(ConstructorDeclaration left, ConstructorDeclaration right,
                                         List<List<String>> types) {
        boolean strict = false;
        for (int i = 0; i < types.size(); i++) {
            int a = distance(left.getParameter(i), types.get(i));
            int b = distance(right.getParameter(i), types.get(i));
            if (a > b) {
                return false;
            }
            strict |= a < b;
        }
        return strict;
    }

    private static int distance(Parameter parameter, List<String> types) {
        if (types.isEmpty()) {
            return -1;
        }
        String formal = LocalTypes.typeName(parameter.getType());
        if (formal.equals("Object") && types.contains("Throwable")) {
            return types.size();
        }
        return types.indexOf(formal);
    }
}
