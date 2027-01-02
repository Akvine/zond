package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Символы идентификаторов живут в пределах одного вызова. Переданный параметр сохраняет символ вызывающего. */
public final class PersistenceKeys {
    private static final Set<String> STABLE = Set.of("byte", "short", "int", "long", "char", "Byte", "Short",
            "Integer", "Long", "Character", "String", "UUID", "BigInteger");

    private final Map<Node, String> bindings = new IdentityHashMap<>();
    private final Sequence sequence;

    public static final class Sequence {
        private int next;

        public String issue() {
            return "symbol/" + ++next;
        }
    }

    public PersistenceKeys() {
        this(new Sequence());
    }

    public PersistenceKeys(Sequence sequence) {
        this.sequence = sequence;
    }

    public PersistenceKeys bind(MethodCallExpr site, MethodDeclaration target) {
        PersistenceKeys nested = new PersistenceKeys(sequence);
        for (int i = 0; i < Math.min(site.getArguments().size(), target.getParameters().size()); i++) {
            Parameter parameter = target.getParameter(i);
            if (!parameter.isVarArgs() && STABLE.contains(LocalTypes.typeName(parameter.getType()))) {
                String actual = identify(site.getArgument(i));
                if (actual != null) {
                    nested.bindings.put(parameter, actual);
                }
            }
        }
        return nested;
    }

    public String identify(Expression expression) {
        Expression key = Nodes.unwrap(expression);
        if (key.isIntegerLiteralExpr() || key.isLongLiteralExpr() || key.isStringLiteralExpr()) {
            return "literal/" + key;
        }
        if (!key.isNameExpr()) {
            return null;
        }
        Node declared = LocalTypes.aliasRoot(key).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)
                || !LocalTypes.declaredType(declared).filter(STABLE::contains).isPresent()) {
            return null;
        }
        if (declared instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
            Expression initial = variable.getInitializer().map(Nodes::unwrap).orElse(null);
            if (initial != null && initial.isLiteralExpr()) {
                return identify(initial);
            }
        } else if (!(declared instanceof Parameter)) {
            return null;
        }
        return bindings.computeIfAbsent(declared, ignored -> sequence.issue());
    }
}
