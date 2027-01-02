package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;

/** Текст непуст после strip() во всех известных вариантах присваивания. */
public final class NonBlankText {
    private static final String OPTIONAL = "java.util.Optional";
    private static final int MAX_DEPTH = 8;
    private int remaining = 32;

    private NonBlankText() {
    }

    public static boolean proven(Expression value, CallFrame frame) {
        return new NonBlankText().verify(value, frame, 0);
    }

    private boolean verify(Expression input, CallFrame frame, int depth) {
        if (input == null || depth >= MAX_DEPTH || --remaining < 0) {
            return false;
        }
        Expression value = Nodes.unwrap(input);
        String known = frame.facts().text(value);
        if (known != null) {
            return !known.isBlank();
        }
        if (value instanceof MethodCallExpr call) {
            Expression pattern = pattern(call);
            if (pattern != null) {
                String format = frame.facts().text(pattern);
                return format != null && FormattedValues.hasLiteralText(format);
            }
            return filtered(call) && verify(fallback(call), frame, depth + 1);
        }
        List<Expression> alternatives = frame.definitions().alternatives(value);
        return !alternatives.isEmpty()
                && alternatives.stream().allMatch(option -> verify(option, frame, depth + 1));
    }

    private static Expression pattern(MethodCallExpr call) {
        if (call.getNameAsString().equals("format") && !call.getArguments().isEmpty()
                && LibrarySymbols.qualified(call, "java.lang.String")) {
            int index = FormattedValues.locale(call.getArgument(0)) ? 1 : 0;
            return index < call.getArguments().size() ? call.getArgument(index) : null;
        }
        return call.getNameAsString().equals("formatted")
                ? call.getScope().filter(scope -> LibraryTypes.isType(scope, "java.lang.String")).orElse(null) : null;
    }

    private static Expression fallback(MethodCallExpr call) {
        Expression value = Nodes.unwrap(call.getArgument(0));
        if (call.getNameAsString().equals("orElse")) {
            return value;
        }
        return value instanceof LambdaExpr lambda && lambda.getParameters().isEmpty()
                ? OptionalTransform.result(lambda) : null;
    }

    private static boolean filtered(MethodCallExpr call) {
        if (call.getArguments().size() != 1
                || !(call.getNameAsString().equals("orElseGet") || call.getNameAsString().equals("orElse"))
                || !(call.getScope().orElse(null) instanceof MethodCallExpr filter)
                || !filter.getNameAsString().equals("filter") || filter.getArguments().size() != 1
                || !(filter.getArgument(0) instanceof MethodReferenceExpr predicate)
                || filter.getScope().isEmpty() || !optional(filter.getScope().get())) {
            return false;
        }
        String owner = switch (predicate.getIdentifier()) {
            case "hasText" -> "org.springframework.util.StringUtils";
            case "isNotBlank" -> "org.apache.commons.lang3.StringUtils";
            default -> null;
        };
        return owner != null && (OptionalTransform.owner(predicate, owner)
                || ProjectDeclarations.of(predicate).find(predicate.getScope().toString(), predicate)
                .flatMap(TypeDeclaration::getFullyQualifiedName).filter(owner::equals).isPresent());
    }

    private static boolean optional(Expression input) {
        Expression current = input;
        for (int step = 0; step < MAX_DEPTH && current instanceof MethodCallExpr call; step++) {
            if ((call.getNameAsString().equals("of") || call.getNameAsString().equals("ofNullable"))
                    && LibrarySymbols.qualified(call, OPTIONAL)) {
                return true;
            }
            if (!call.getNameAsString().equals("map") || call.getScope().isEmpty()) {
                break;
            }
            current = call.getScope().get();
        }
        return LibraryTypes.isType(current, OPTIONAL);
    }
}
