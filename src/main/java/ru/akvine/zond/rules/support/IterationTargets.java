package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Ограничивает виртуальный вызов фактическими элементами замкнутой коллекции. */
public final class IterationTargets {
    private IterationTargets() {
    }

    public static List<MethodDeclaration> select(MethodCallExpr call, List<MethodDeclaration> targets,
                                                 ProjectClasses classes) {
        if (!(call.getScope().orElse(null) instanceof NameExpr name)) {
            return targets;
        }
        List<Expression> elements = elements(name);
        if (elements.isEmpty()) {
            return targets;
        }
        Set<TypeDeclaration<?>> owners = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Expression element : elements) {
            if (!(Nodes.unwrap(element) instanceof ObjectCreationExpr instance)
                    || instance.getAnonymousClassBody().isPresent()) {
                return targets;
            }
            ClassOrInterfaceDeclaration type = classes.resolve(instance.getType()).orElse(null);
            if (type == null) {
                return targets;
            }
            owners.add(type);
            owners.addAll(ProjectDeclarations.of(type).ancestors(type));
        }
        return targets.stream().filter(target -> owners.contains(target.getParentNode().orElse(null))).toList();
    }

    private static List<Expression> elements(NameExpr name) {
        Node iteration = Loops.enclosingIteration(name).orElse(null);
        Node declaration = LocalTypes.findDeclaration(name).orElse(null);
        if (iteration == null || declaration == null || !ReachingDefinitions.of(Nodes.enclosingCallable(name).orElse(iteration))
                .definitionsOf(name).filter(defs -> defs.size() == 1 && defs.iterator().next() == declaration).isPresent()) {
            return List.of();
        }
        if (iteration instanceof ForEachStmt loop && loop.getVariable().getVariable(0) == declaration) {
            return FixedTestInputs.elements(loop.getIterable(), false);
        }
        if (!(iteration instanceof LambdaExpr lambda)
                || !(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("forEach") || call.getScope().isEmpty()
                || lambda.getParameters().isEmpty() || lambda.getParameters().size() > 2
                || lambda.getParameters().getLast().orElse(null) != declaration) {
            return List.of();
        }
        return FixedTestInputs.elements(call.getScope().get(), lambda.getParameters().size() == 2);
    }
}
