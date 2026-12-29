package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PersistenceAccessors;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

/** Передача DTO во вспомогательный метод, который читает только одно и то же поле. */
public final class LogParameterField {
    private static final int MAX_DEPTH = 6;
    private static final int MAX_USES = 128;

    private final Map<Parameter, Map<TypeDeclaration<?>, Optional<String>>> projections = new IdentityHashMap<>();
    private final PersistenceAccessors effects;

    public LogParameterField(PersistenceAccessors effects) {
        this.effects = effects;
    }

    public Optional<String> find(Parameter parameter, TypeDeclaration<?> owner) {
        Map<TypeDeclaration<?>, Optional<String>> byOwner = projections.computeIfAbsent(parameter,
                ignored -> new IdentityHashMap<>());
        return byOwner.computeIfAbsent(owner, type -> Optional.ofNullable(read(parameter, type, 0, new Budget())));
    }

    public static final class Budget {
        private int remaining = MAX_USES;

        public boolean take() {
            return remaining-- > 0;
        }
    }

    public String read(Parameter parameter, TypeDeclaration<?> owner, int depth, Budget budget) {
        if (depth >= MAX_DEPTH || parameter.isVarArgs() || ConstantValues.isReassigned(parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration target)
                || target.getBody().isEmpty()) {
            return null;
        }
        String field = null;
        for (NameExpr name : target.getBody().get().findAll(NameExpr.class)) {
            if (!budget.take()) {
                return null;
            }
            if (LocalTypes.aliasRoot(name).orElse(null) != parameter) {
                continue;
            }
            Node parent = name.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (Nodes.isInNestedScope(name, target)) {
                return null;
            }
            String used = selected(name, parent, owner, depth, budget);
            if (used == null || field != null && !field.equals(used)) {
                return null;
            }
            field = used;
        }
        return field;
    }

    public String selected(NameExpr name, Node parent, TypeDeclaration<?> owner, int depth, Budget budget) {
        if (parent instanceof FieldAccessExpr field && field.getScope() == name
                && !(field.getParentNode().orElse(null) instanceof AssignExpr assign && assign.getTarget() == field)) {
            return DeclaredMembers.of(owner).field(field.getNameAsString()).map(VariableDeclarator::getNameAsString)
                    .orElse(null);
        }
        if (!(parent instanceof MethodCallExpr call)) {
            return null;
        }
        if (call.getScope().orElse(null) == name && call.getArguments().isEmpty()) {
            return effects.resolve(call, owner).filter(effect -> effect.action() == PersistenceAccessors.Action.READ)
                    .map(PersistenceAccessors.Access::field).orElse(null);
        }
        MethodDeclaration nested = CallFrame.target(call);
        if (nested != null) {
            for (int index = 0; index < call.getArguments().size(); index++) {
                if (call.getArgument(index) == name) {
                    return read(nested.getParameter(index), owner, depth + 1, budget);
                }
            }
        }
        return null;
    }
}
