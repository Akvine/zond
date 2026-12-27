package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.JmixScreenDescriptors;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.Guards;

import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

import static ru.akvine.zond.rules.flow.JmixComponentContracts.annotationValue;

/** Контракт Jmix Classic UI для синхронного вызова действия через связанный элемент экрана. */
public final class JmixEnabledRules {
    private static final Set<String> BYPASS = Set.of("actionPerform", "click", "setAction", "setEnabled",
            "setEnabledRule", "removeEnabledRule", "removeAllEnabledRules", "setHandler");

    private JmixEnabledRules() {
    }

    public static boolean requiresSelection(MethodDeclaration handler, JmixScreenDescriptors screen, XmlElement grid,
                                            BiPredicate<Expression, Boolean> selected) {
        String id = annotationValue(handler, "Subscribe", "value");
        if (id.isEmpty()) {
            id = annotationValue(handler, "Subscribe", "id");
        }
        if (!screen.guardedByAction(id) || !declaredAction(grid, id) || !JmixCallbackContracts.actionHandler(handler)
                || !(handler.getParentNode().orElse(null) instanceof TypeDeclaration<?> controller)) {
            return false;
        }
        // Прямой вызов actionPerform() не проверяет enabledRule.
        ControllerUses uses = ControllerUses.of(handler);
        for (String bypass : BYPASS) {
            if (uses.referenced(bypass) || !uses.calls(bypass).isEmpty()) {
                return false;
            }
        }
        for (MethodDeclaration candidate : controller.getMethods()) {
            if (candidate.isPrivate() && candidate.getParameters().isEmpty()
                    && candidate.getType().isPrimitiveType() && candidate.getType().asString().equals("boolean")
                    && id.equals(annotationValue(candidate, "Install", "to"))
                    && annotationValue(candidate, "Install", "subject").equals("enabledRule")
                    && JmixCallbackContracts.componentBinding(candidate, "Install")
                    && provesSelection(candidate, selected)) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaredAction(XmlElement grid, String id) {
        String prefix = grid.attribute("id") + ".";
        if (!id.startsWith(prefix) || id.length() == prefix.length()) {
            return false;
        }
        List<XmlElement> matches = grid.child("actions").stream().flatMap(list -> list.children("action").stream())
                .filter(item -> id.equals(prefix + item.attribute("id"))).toList();
        return matches.size() == 1 && matches.get(0).attribute("type").isBlank();
    }

    private static boolean provesSelection(MethodDeclaration rule, BiPredicate<Expression, Boolean> selected) {
        BlockStmt body = rule.getBody().orElse(null);
        return body != null && body.getStatements().size() == 1
                && body.getStatement(0) instanceof ReturnStmt result
                && result.getExpression().filter(test -> Guards.implies(test, true, selected)).isPresent();
    }
}
