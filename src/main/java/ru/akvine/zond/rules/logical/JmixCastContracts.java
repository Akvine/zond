package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.Optional;
import java.util.Set;

public final class JmixCastContracts {
    private static final Set<String> DATE_TYPES = Set.of("TIMESTAMP", "DATE");

    private JmixCastContracts() {
    }

    /** Проверяем каждое добавление в локальный SaveContext и передачу контекста наружу. */
    public static boolean homogeneousSave(CastExpr cast) {
        if (!(LocalTypes.findDeclaration(Nodes.unwrap(cast.getExpression())).orElse(null) instanceof Parameter element)
                || !(element.getParentNode().orElse(null) instanceof LambdaExpr lambda)
                || !(lambda.getParentNode().orElse(null) instanceof MethodCallExpr map)
                || !map.getNameAsString().equals("map") || lambda.getParameters().size() != 1
                || !(map.getScope().orElse(null) instanceof MethodCallExpr stream)
                || !stream.getNameAsString().equals("stream")
                || !(stream.getScope().orElse(null) instanceof MethodCallExpr getter)
                || !getter.getNameAsString().equals("getEntitiesToSave")) {
            return false;
        }
        VariableDeclarator context = getter.getScope().flatMap(LocalTypes::stableLocal).orElse(null);
        Node method = Nodes.enclosingCallable(cast).orElse(null);
        if (context == null || method == null || !(context.getInitializer().orElse(null) instanceof ObjectCreationExpr init)
                || !init.getArguments().isEmpty() || init.getAnonymousClassBody().isPresent()
                || !LibraryTypes.isType(init.getType(), "io.jmix.core.SaveContext")) {
            return false;
        }
        boolean saved = false;
        for (NameExpr use : method.findAll(NameExpr.class)) {
            if (!use.getNameAsString().equals(context.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != context) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)) {
                return false;
            }
            if (call.getScope().orElse(null) != use) {
                if (!call.getNameAsString().equals("save") || call.getArguments().size() != 1
                        || call.getScope().flatMap(LocalTypes::typeOf).filter("DataManager"::equals).isEmpty()) {
                    return false;
                }
                continue;
            }
            if (call == getter || safeInspection(call)) {
                continue;
            }
            if (!(call.getParentNode().orElse(null) instanceof ExpressionStmt)) {
                return false;
            }
            if (call.getNameAsString().equals("removing")) {
                continue;
            }
            if (!call.getNameAsString().equals("saving") || call.getArguments().size() != 1
                    || LibraryTypes.declared(call.getArgument(0)).filter(type -> CastChecks.matches(type, cast.getType())).isEmpty()) {
                return false;
            }
            saved = true;
        }
        return saved;
    }

    private static boolean safeInspection(MethodCallExpr getter) {
        return Set.of("getEntitiesToSave", "getEntitiesToRemove").contains(getter.getNameAsString())
                && getter.getParentNode().orElse(null) instanceof MethodCallExpr inspection
                && inspection.getScope().orElse(null) == getter
                && Set.of("size", "isEmpty").contains(inspection.getNameAsString());
    }

    /** В контроллере тип значения выбирают отдельно от компонента. Проверка зависит от синхронности событий UI. */
    public static Optional<String> selectedDateField(CastExpr cast) {
        Node method = Nodes.enclosingCallable(cast).orElse(null);
        if (method == null || !LibraryTypes.isType(cast.getType(), "java.util.Date")
                || !(Nodes.unwrap(cast.getExpression()) instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator local)
                || ReachingDefinitions.of(method).definitionsOf(name)
                .filter(definitions -> definitions.size() == 1 && definitions.iterator().next() == local).isEmpty()
                || !(local.getInitializer().orElse(null) instanceof MethodCallExpr value)
                || !value.getNameAsString().equals("getValue")
                || !value.getArguments().isEmpty() || value.getScope().flatMap(LibraryTypes::declared)
                .filter(type -> LibraryTypes.isType(type, "io.jmix.ui.component.Field")).isEmpty()) {
            return Optional.empty();
        }
        SwitchEntry branch = cast.findAncestor(SwitchEntry.class).orElse(null);
        ClassOrInterfaceDeclaration owner = cast.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (branch == null || branch.getLabels().size() != 1 || !(branch.getParentNode().orElse(null) instanceof SwitchStmt choice)
                || !(LocalTypes.findDeclaration(choice.getSelector()).orElse(null) instanceof Parameter)
                || owner == null || !Annotations.has(owner, "UiController")) {
            return Optional.empty();
        }
        return branch.getLabels().getFirst().map(Expression::toString).filter(DATE_TYPES::contains);
    }
}
