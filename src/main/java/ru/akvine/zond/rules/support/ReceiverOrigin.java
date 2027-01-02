package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import ru.akvine.zond.rules.support.CallChains.Step;

import java.util.List;

/** Выражение, задающее объект в конкретном пути вызовов. У неявного this это может быть вызов на несколько шагов выше. */
public record ReceiverOrigin(Expression value, Step caller) {
    public static ReceiverOrigin of(Node entry, Step caller, MethodCallExpr call) {
        while (true) {
            Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
            if (scope != null && !scope.isThisExpr() && !scope.isSuperExpr()) {
                return new ReceiverOrigin(scope, caller);
            }
            if (caller == null || caller.method().isStatic()
                    || scope != null && (scope.isThisExpr() && scope.asThisExpr().getTypeName().isPresent()
                    || scope.isSuperExpr() && scope.asSuperExpr().getTypeName().isPresent())) {
                return null;
            }
            Node incoming = caller.incoming() == null ? entry : caller.incoming();
            if (!(incoming instanceof MethodCallExpr parent)
                    || !parent.getNameAsString().equals(caller.method().getNameAsString())) {
                return null;
            }
            caller = caller.previous();
            call = parent;
        }
    }

    /** null означает отсутствие ограничения. Список хранит именно узлы методов, не равные по тексту копии. */
    public List<MethodDeclaration> targets(CallGraph graph, Node entry, MethodDeclaration contract) {
        ProjectClasses classes = graph.classes();
        TypeDeclaration<?> concrete = ReceiverBinding.resolve(value, entry, caller, classes, 12);
        if (concrete != null) {
            MethodDeclaration selected = ReceiverBinding.select(concrete, contract);
            return selected == null ? null : List.of(selected);
        }
        Node declaration = LocalTypes.findDeclaration(value).orElse(null);
        if (declaration instanceof TypePatternExpr pattern) {
            return PatternReceiver.targets(pattern, caller, graph, entry, contract);
        }
        // Даже если фабрика виртуальная, её результат обязан соблюдать объявленный тип.
        TypeDeclaration<?> bound = LibraryTypes.declarationType(declaration).flatMap(type -> type.toClassOrInterfaceType())
                .flatMap(classes::resolveType).orElse(null);
        if (bound == null || !(contract.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || bound == owner || !ProjectHierarchy.satisfies(bound, owner) || contract.getBody().isPresent()) {
            return null;
        }
        List<MethodDeclaration> methods = classes.hierarchy().implementations(bound, contract);
        return methods.isEmpty() ? null : methods;
    }
}
