package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Map;

/** Значения внешнего метода доступны локальному классу после выхода из этого метода. */
public final class FlowCaptures {
    private FlowCaptures() {
    }

    public static void initialize(CallableDeclaration<?> method, BlockStmt body, FlowState state,
                                  Map<String, String> declared, Map<String, String> primitives) {
        if (Nodes.enclosingCallable(method).isEmpty()) {
            return;
        }
        for (NameExpr use : body.findAll(NameExpr.class)) {
            String name = use.getNameAsString();
            if (state.has(name) || Nodes.enclosingCallable(use).orElse(null) != method) {
                continue;
            }
            Node binding = LocalTypes.findDeclaration(use).orElse(null);
            if (binding == null || Nodes.isInside(binding, method) || Nodes.enclosingCallable(binding).isEmpty()
                    || ConstantValues.isReassigned(binding)) {
                continue;
            }
            boolean variadic = false;
            Type type;
            if (binding instanceof Parameter parameter) {
                type = parameter.getType();
                variadic = parameter.isVarArgs();
            } else if (binding instanceof VariableDeclarator local
                    && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
                type = local.getType();
            } else {
                continue;
            }
            String description = FlowInitialValues.declaredType(type) + (variadic ? "[]" : "");
            declared.put(name, description);
            if (type.isPrimitiveType() && !variadic) {
                primitives.put(name, description);
            }
            state.assign(name, variadic ? FlowValue.unknown() : FlowInitialValues.typedUnknown(type));
        }
    }
}
