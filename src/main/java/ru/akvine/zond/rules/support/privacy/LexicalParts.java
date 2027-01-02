package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Set;

/** Разбиение текста сохраняет происхождение частей. Локальное имя tokens само по себе не доказывает авторизацию. */
public final class LexicalParts {
    private static final String PATTERN = "java.util.regex.Pattern";
    private static final String SPRING = "org.springframework.util.StringUtils";
    private static final Set<String> SPLITTERS = Set.of("commaDelimitedListToStringArray", "commaDelimitedListToSet",
            "delimitedListToStringArray", "tokenizeToStringArray");

    private LexicalParts() {
    }

    public static boolean lexicalName(Node write) {
        return write instanceof VariableDeclarator local && local.getNameAsString().equals("tokens")
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                && local.getInitializer().map(Nodes::unwrap).filter(MethodCallExpr.class::isInstance)
                .map(MethodCallExpr.class::cast).map(LexicalParts::input).isPresent();
    }

    public static Expression input(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (call.getArguments().isEmpty()) {
            return null;
        }
        if (SPLITTERS.contains(name) && (LibrarySymbols.qualified(call, SPRING)
                || Types.declaration(call).flatMap(method -> method.findAncestor(TypeDeclaration.class))
                .flatMap(owner -> owner.getFullyQualifiedName()).filter(SPRING::equals).isPresent())) {
            return call.getArgument(0);
        }
        if (!(name.equals("split") || name.equals("splitWithDelimiters") || name.equals("splitAsStream"))
                || call.getScope().isEmpty() || call.getArguments().size() > 2) {
            return null;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (!name.equals("splitAsStream") && LibraryTypes.isType(scope, "java.lang.String")) {
            return scope;
        }
        if (LibraryTypes.isType(scope, PATTERN) || scope instanceof MethodCallExpr compiled
                && compiled.getNameAsString().equals("compile") && LibrarySymbols.qualified(compiled, PATTERN)) {
            return call.getArgument(0);
        }
        return null;
    }
}
