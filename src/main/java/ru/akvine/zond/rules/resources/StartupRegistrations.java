package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Заполнение реестра через вспомогательные методы, включая статические импорты из других классов. */
public final class StartupRegistrations {
    private static final Set<String> CALLBACKS = Set.of("Scheduled", "Async", "EventListener", "Override",
            "RequestMapping", "GetMapping", "PostMapping", "KafkaListener", "RabbitListener", "JmsListener");
    private static final Set<String> COLLECTIONS = Set.of("List", "Set", "Collection", "Map", "Iterable");
    private final List<SourceFile> sources;

    public StartupRegistrations(List<SourceFile> sources) {
        this.sources = sources;
    }

    public boolean onlyAtStartup(MethodCallExpr site) {
        return onlyAtStartup(site, 3);
    }

    private boolean onlyAtStartup(MethodCallExpr site, int depth) {
        if (!immediate(site)) {
            return false;
        }
        if (CodeContexts.isStartup(site)) {
            return true;
        }
        if (depth == 0 || !(Nodes.enclosingCallable(site).orElse(null) instanceof MethodDeclaration target)
                || !(target.isStatic() || target.isPrivate()) || Annotations.hasAny(target, CALLBACKS)
                || !(target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner.getMethodsByName(target.getNameAsString()).size() != 1) {
            return false;
        }
        String name = target.getNameAsString();
        List<CallGraph.Call> callers = CallGraph.incoming(sources).uniqueCallsTo(target);
        boolean found = false;
        for (SourceFile source : sources) {
            if (source.nodesOf(MethodReferenceExpr.class).stream().anyMatch(ref -> name.equals(ref.getIdentifier()))) {
                return false;
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!name.equals(call.getNameAsString())) {
                    continue;
                }
                if (callers.stream().noneMatch(edge -> edge.site() == call) && !staticImport(call, owner, target)) {
                    return false;
                }
                if (!onlyAtStartup(call, depth - 1)) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    private boolean staticImport(MethodCallExpr call, ClassOrInterfaceDeclaration owner, MethodDeclaration method) {
        if (!method.isStatic() || call.getScope().isPresent() || method.getParameters().size() != call.getArguments().size()) {
            return false;
        }
        String exact = owner.getFullyQualifiedName().orElse(null);
        return exact != null && call.findCompilationUnit().filter(unit -> unit.getImports().stream()
                .anyMatch(item -> item.isStatic() && item.getNameAsString().equals(item.isAsterisk()
                        ? exact : exact + "." + method.getNameAsString()))).isPresent();
    }

    private boolean immediate(MethodCallExpr site) {
        Node node = site;
        while (node != null && !(node instanceof MethodDeclaration)) {
            if (node instanceof LambdaExpr lambda && (!(node.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || !call.getNameAsString().equals("forEach") || call.getArguments().size() != 1
                    || call.getArgument(0) != lambda
                    || call.getScope().flatMap(LocalTypes::typeOf).filter(COLLECTIONS::contains).isEmpty())) {
                return false;
            }
            node = node.getParentNode().orElse(null);
        }
        return true;
    }
}
