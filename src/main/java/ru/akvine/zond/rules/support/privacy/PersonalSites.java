package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Secrets;
import ru.akvine.zond.rules.support.privacy.PersonalData.Category;

import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

/** Сопоставляет константу с конкретным полем или аргументом. Соседние аргументы не наследуют назначение поля. */
public final class PersonalSites {
    private static final Set<String> PAIRS = Set.of("put", "putIfAbsent", "set", "setProperty", "add",
            "param", "addParameter", "queryParam", "setParameter", "addProperty", "field", "addAttribute",
            "withProperty", "addHeader", "setHeader", "header", "addKeyValue", "getProperty", "getOrDefault");

    private PersonalSites() {
    }

    public static void arguments(MethodCallExpr call, BiConsumer<Category, Expression> sink) {
        List<Expression> args = call.getArguments();
        if (args.isEmpty()) {
            return;
        }
        String method = call.getNameAsString();
        if (args.size() == 1) {
            if (method.length() >= 3 && !method.startsWith("is") && !method.startsWith("get")) {
                binding(method, args.getFirst(), sink);
            }
            return;
        }
        if (args.size() == 2 && PAIRS.contains(method) && JavaCredentialSites.existingEntry(call) == null
                || CredentialApis.isMapFactory(call)) {
            for (int i = 0; i < args.size(); i += 2) {
                String name = JavaCredentialSites.text(args.get(i)).orElse("");
                binding(name, args.get(i + 1), sink);
            }
        }
    }

    public static void binding(String name, Expression input, BiConsumer<Category, Expression> sink) {
        Category category = PersonalData.named(name);
        if (category != null && category != Category.CVV && (category != Category.CARD || !Secrets.isSecretName(name))) {
            sink.accept(category, Nodes.unwrap(input));
        }
    }

    public static void literal(Category category, Expression input, BiConsumer<Category, String> consumer) {
        literal(category, input, null, consumer);
    }

    public static void literal(Category category, Expression input, InputPaths paths, BiConsumer<Category, String> consumer) {
        if (input.isIntegerLiteralExpr() || input.isLongLiteralExpr()) {
            String digits = input.asLiteralStringValueExpr().getValue().replace("_", "");
            if (digits.endsWith("L") || digits.endsWith("l")) {
                digits = digits.substring(0, digits.length() - 1);
            }
            consumer.accept(category, digits);
            return;
        }
        CredentialText.alternatives(input, paths).forEach(value -> consumer.accept(category, value.text()));
    }
}
