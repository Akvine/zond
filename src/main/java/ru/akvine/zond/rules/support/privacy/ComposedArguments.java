package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.privacy.ForwardedArguments.Hop;
import ru.akvine.zond.rules.support.text.StringBranches;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Собираем только полную строку в контексте вызова. Ни один фрагмент не считается готовым значением. */
public final class ComposedArguments {
    private static final Set<String> OPERATIONS = Set.of("concat", "join", "format", "formatted");

    private ComposedArguments() {
    }

    public static boolean matches(Expression input, CallableDeclaration<?> owner) {
        Expression value = LocalTypes.initialExpression(input);
        if (!(value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS)
                && !(value instanceof MethodCallExpr call && OPERATIONS.contains(call.getNameAsString()))) {
            return false;
        }
        return value.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(LocalTypes.initialExpression(name))
                .filter(Parameter.class::isInstance)
                .filter(parameter -> parameter.getParentNode().orElse(null) == owner).isPresent()).isPresent();
    }

    public static List<CredentialText.Constant> values(InputPaths paths) {
        List<CredentialText.Constant> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (List<Hop> chain : paths.chains()) {
            Hop outer = chain.getLast();
            if (!outer.composed() || !(outer.site() instanceof NodeWithArguments<?> site)) {
                continue;
            }
            CallFrame caller = new CallFrame(outer.site());
            CallFrame frame = caller.enter(site, outer.target());
            StringBranches.Alternatives bound = StringBranches.possible(outer.read(), frame,
                    facts -> InputPaths.reachable(chain, facts));
            if (bound.values().stream().noneMatch(value -> value.text() != null)) {
                continue;
            }
            // Литерал, известный и без подстановки, уже диагностируется внутри самого метода.
            Set<String> direct = new HashSet<>();
            for (StringBranches.Value candidate : StringBranches.possible(outer.read()).values()) {
                if (candidate.text() != null) {
                    direct.add(candidate.text());
                }
            }
            boolean conditional = bound.incomplete() || bound.values().size() > 1;
            for (StringBranches.Value candidate : bound.values()) {
                String text = candidate.text();
                if (text != null && !direct.contains(text) && seen.add(text)) {
                    result.add(new CredentialText.Constant(text, conditional));
                }
            }
        }
        return result;
    }
}
