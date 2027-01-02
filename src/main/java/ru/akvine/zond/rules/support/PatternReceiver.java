package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import ru.akvine.zond.rules.support.CallChains.Step;

import java.util.List;

/**
 * Внутри instanceof объект удовлетворяет и типу шаблона, и контракту исходного аргумента.
 * Передача через Object не должна смешивать все реализации проверяемого интерфейса.
 */
public final class PatternReceiver {
    private PatternReceiver() {
    }

    /** Как и в ReceiverOrigin, при неоднозначности null оставляет исходные цели вызова. */
    public static List<MethodDeclaration> targets(TypePatternExpr pattern, Step caller, CallGraph graph,
                                                   Node entry, MethodDeclaration contract) {
        if (!(pattern.getParentNode().orElse(null) instanceof InstanceOfExpr test)
                || ConstantValues.isReassigned(pattern)) {
            return null;
        }
        ProjectClasses classes = graph.classes();
        Expression value = Nodes.unwrap(test.getExpression());
        TypeDeclaration<?> concrete = ReceiverBinding.resolve(value, entry, caller, classes, 12);
        if (concrete != null) {
            MethodDeclaration selected = ReceiverBinding.select(concrete, contract);
            return selected == null ? null : List.of(selected);
        }
        if (contract.getBody().isPresent() || caller == null
                || !(contract.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return null;
        }
        TypeDeclaration<?> required = pattern.getType().toClassOrInterfaceType()
                .flatMap(classes::resolveType).orElse(null);
        if (required == null || !ProjectHierarchy.satisfies(required, owner)) {
            return null;
        }
        TypeDeclaration<?> actual = argumentType(value, caller, classes, entry);
        if (actual == null || actual == required || ProjectHierarchy.satisfies(required, actual)) {
            return null;
        }
        List<MethodDeclaration> allowed = classes.hierarchy().implementations(actual, contract, required);
        return allowed.isEmpty() ? null : allowed;
    }

    /** Через каждый вызов идём только по позиции неизменённого параметра того же метода. */
    public static TypeDeclaration<?> argumentType(Expression value, Step caller, ProjectClasses classes, Node entry) {
        TypeDeclaration<?> bound = null;
        for (Step step = caller; step != null; step = step.previous()) {
            if (!(LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter)
                    || parameter.getParentNode().orElse(null) != step.method()
                    || parameter.isVarArgs() || ConstantValues.isReassigned(parameter)) {
                break;
            }
            Node site = step.incoming() == null ? entry : step.incoming();
            int position = step.method().getParameters().indexOf(parameter);
            if (!(site instanceof MethodCallExpr call)
                    || !call.getNameAsString().equals(step.method().getNameAsString())
                    || position < 0 || position >= call.getArguments().size()) {
                break;
            }
            value = Nodes.unwrap(call.getArgument(position));
            TypeDeclaration<?> supplied = LibraryTypes.declared(value)
                    .flatMap(type -> type.toClassOrInterfaceType())
                    .flatMap(classes::resolveType).orElse(null);
            if (supplied != null && ProjectHierarchy.satisfies(supplied, bound)) {
                bound = supplied;
            }
        }
        return bound;
    }
}
