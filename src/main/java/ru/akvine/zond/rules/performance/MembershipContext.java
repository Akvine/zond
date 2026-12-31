package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.MembershipCallers.Binding;
import ru.akvine.zond.rules.performance.MembershipSources.Origin;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ConstructorFields;
import ru.akvine.zond.rules.support.IndirectCalls;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PersistenceAccessors;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Уточнение реализации Collection в месте создания объекта и при передаче аргумента в метод с циклом. */
public final class MembershipContext {
    private static final int MAX_INPUTS = 64;
    private static final int MAX_DEPTH = 8;
    private final List<SourceFile> sources;
    private final MembershipSources inputs;
    private final ConstructorFields fields = new ConstructorFields(new PersistenceAccessors());

    public MembershipContext(List<SourceFile> sources, MembershipSources inputs) {
        this.sources = sources;
        this.inputs = inputs;
    }

    public Binding owner(Origin origin, Node holder) {
        if (holder == null) {
            return null;
        }
        Binding binding = new Binding(origin, holder);
        if (!(holder instanceof VariableDeclarator local) || ConstantValues.isReassigned(local)
                || !(local.getInitializer().orElse(null) instanceof ObjectCreationExpr creation)
                || !(origin.declaration() instanceof VariableDeclarator field)
                || !(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || declaration.isStatic() || !(declaration.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || ProjectClasses.of(sources).resolveType(creation.getType()).orElse(null) != owner
                || !declaration.isFinal() && changedOutsideConstructor(owner, field)) {
            return binding;
        }
        Integer position = fields.of(creation, owner).get(field.getNameAsString());
        if (position == null || position < 0 || position >= creation.getArguments().size()) {
            return binding;
        }
        Expression argument = creation.getArgument(position);
        if (IterationBounds.isSmallSource(argument)) {
            return null;
        }
        Origin actual = inputs.expression(argument, origin.access(), creation, 0);
        if (actual != null) {
            return new Binding(actual);
        }
        return LocalTypes.findDeclaration(argument).isPresent() ? null : binding;
    }

    public static boolean changedOutsideConstructor(TypeDeclaration<?> owner, VariableDeclarator field) {
        return owner.findFirst(AssignExpr.class, assignment ->
                !(Nodes.invocationOwner(assignment).orElse(null) instanceof ConstructorDeclaration)
                        && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == field).isPresent();
    }

    public Repeated inLoop(Origin origin, Node loop, List<Expression> path) {
        if (origin.linear() || origin.access().arrayAssumption()
                && origin.declaration().getParentNode().orElse(null) instanceof FieldDeclaration) {
            return new Repeated(origin, loop, path);
        }
        Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return specialize(origin, loop, path, visited, 0);
    }

    public Repeated specialize(Origin origin, Node loop, List<Expression> path, Set<Node> visited, int depth) {
        if (depth >= MAX_DEPTH || visited.size() >= MAX_INPUTS || !(origin.declaration() instanceof Parameter parameter)
                || !visited.add(parameter) || parameter.isVarArgs() || ConstantValues.isReassigned(parameter)) {
            return null;
        }
        Node scope = parameter.getParentNode().orElse(null);
        if (scope instanceof ConstructorDeclaration constructor) {
            int position = constructor.getParameters().indexOf(parameter);
            List<ObjectCreationExpr> creations = IndirectCalls.of(sources).creationsOf(constructor);
            if (creations.isEmpty() && origin.access().arrayAssumption()) {
                return new Repeated(origin, loop, path);
            }
            for (ObjectCreationExpr site : creations) {
                Repeated match = argument(site, site.getArgument(position), origin, loop, path, visited, depth);
                if (match != null) {
                    return match;
                }
            }
        } else if (scope instanceof MethodDeclaration method) {
            int position = method.getParameters().indexOf(parameter);
            List<CallGraph.Invocation> invocations = CallGraph.invocations(sources).uniqueCallsTo(method);
            if (invocations.isEmpty() && origin.access().arrayAssumption()) {
                return new Repeated(origin, loop, path);
            }
            for (CallGraph.Invocation invocation : invocations) {
                MethodCallExpr site = invocation.site();
                if (position >= site.getArguments().size()) {
                    continue;
                }
                Repeated match = argument(site, site.getArgument(position), origin, loop, path, visited, depth);
                if (match != null) {
                    return match;
                }
            }
        }
        return null;
    }

    public Repeated argument(Expression site, Expression argument, Origin parameter,
                             Node loop, List<Expression> path, Set<Node> visited, int depth) {
        if (TestClasses.isInside(site) || ConstantValues.isUnreachable(site, null)) {
            return null;
        }
        Origin actual = inputs.actualArgument(argument, parameter, site);
        if (actual == null) {
            return null;
        }
        List<Expression> trace = new ArrayList<>(path.size() + 1);
        trace.add(site);
        trace.addAll(path);
        if (actual.linear()) {
            return new Repeated(actual, loop, List.copyOf(trace));
        }
        return specialize(actual, loop, trace, visited, depth + 1);
    }
}
