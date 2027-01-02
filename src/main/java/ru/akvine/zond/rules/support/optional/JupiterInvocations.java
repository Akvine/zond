package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.MethodReferences;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Учитывает ручные вызовы тестов и защищённых методов общей фикстуры, включая вызовы из наследников. */
public final class JupiterInvocations {
    private final List<SourceFile> sources;
    private CallGraph graph;

    public JupiterInvocations(List<SourceFile> sources) {
        this.sources = sources;
    }

    public boolean fixture(MethodDeclaration helper) {
        if (!helper.isProtected() || helper.isStatic()
                || !(helper.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !owner.isAbstract()) {
            return false;
        }
        CompilationUnit unit = owner.findCompilationUnit().orElse(null);
        return sources.stream().anyMatch(file -> file.unit() == unit && ExecutionSources.test(file));
    }

    public Optional<List<MethodCallExpr>> calls(MethodDeclaration target) {
        CompilationUnit unit = target.findCompilationUnit().orElse(null);
        if (unit == null || target.getParameters().stream().anyMatch(parameter -> parameter.isVarArgs())) {
            return Optional.empty();
        }
        String name = target.getNameAsString();
        int count = target.getParameters().size();
        if (unit.findFirst(MethodReferenceExpr.class, ref -> ref.getIdentifier().equals(name)).isPresent()) {
            return Optional.empty();
        }
        List<MethodCallExpr> result = new ArrayList<>();
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class, candidate ->
                candidate.getNameAsString().equals(name) && candidate.getArguments().size() == count)) {
            MethodDeclaration callee = CallFrame.declared(call);
            if (callee == null) {
                return Optional.empty();
            }
            if (callee == target) {
                result.add(call);
            }
        }
        if (!target.isPrivate() && sources.size() > 1 && !collectOutside(target, unit, result)) {
            return Optional.empty();
        }
        return Optional.of(result);
    }

    private boolean collectOutside(MethodDeclaration target, CompilationUnit unit, List<MethodCallExpr> result) {
        if (graph == null) {
            graph = CallGraph.of(sources);
        }
        if (graph.hasInitializerCall(target)) {
            return false;
        }
        for (CallGraph.Call edge : graph.callsTo(target)) {
            if (edge.site().findCompilationUnit().orElse(null) != unit) {
                if (graph.targetsOf(edge.site()).size() != 1) {
                    return false;
                }
                result.add(edge.site());
            }
        }
        if (!graph.testMethod(target)) {
            return graph.testCallsTo(target).isEmpty();
        }
        // Передача метода как функции не даёт гарантий о контексте её будущего вызова.
        String name = target.getNameAsString();
        for (SourceFile file : sources) {
            if (file.unit() == unit) {
                continue;
            }
            for (MethodReferenceExpr ref : file.nodesOf(MethodReferenceExpr.class)) {
                if (ref.getIdentifier().equals(name)) {
                    List<MethodDeclaration> targets = MethodReferences.targets(ref, graph.classes());
                    if (targets.stream().anyMatch(method -> method == target)
                            || targets.isEmpty() && related(ref.findAncestor(TypeDeclaration.class).orElse(null), target)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean related(TypeDeclaration<?> owner, MethodDeclaration target) {
        return owner == null || ProjectDeclarations.of(owner).ancestors(owner).stream()
                .anyMatch(type -> type == target.getParentNode().orElse(null));
    }
}
