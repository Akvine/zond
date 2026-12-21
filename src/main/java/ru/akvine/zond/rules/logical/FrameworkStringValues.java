package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Jmix;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Optional;
import java.util.Set;

public final class FrameworkStringValues {
    private static final String CONTAINER = "io.jmix.ui.model.InstanceContainer";
    private static final Set<String> CONTAINERS = Set.of(CONTAINER, "io.jmix.ui.model.CollectionContainer");

    private FrameworkStringValues() {
    }

    public static boolean required(MethodCallExpr getter) {
        if (!getter.getArguments().isEmpty() || !(getter.getScope().orElse(null) instanceof NameExpr receiver)) {
            return false;
        }
        if (LocalTypes.findDeclaration(receiver).orElse(null) instanceof Parameter parameter) {
            return getter.getNameAsString().equals("getProperty") && isContainerEvent(parameter);
        }
        return readsLoadedColumn(getter, receiver);
    }

    private static boolean isContainerEvent(Parameter parameter) {
        if (parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda) {
            return lambda.getParentNode().orElse(null) instanceof MethodCallExpr register
                    && register.getNameAsString().equals("addItemPropertyChangeListener")
                    && register.getArguments().size() == 1
                    && register.getScope().filter(scope ->
                    CONTAINERS.stream().anyMatch(type -> LibraryTypes.isType(scope, type))).isPresent();
        }
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !Annotations.has(method, "Subscribe")
                || !(parameter.getType() instanceof ClassOrInterfaceType event)
                || !event.getNameAsString().equals("ItemPropertyChangeEvent")) {
            return false;
        }
        return event.getScope().filter(scope -> LibraryTypes.isType(scope, CONTAINER)).isPresent()
                || LibraryTypes.isType(event, CONTAINER + ".ItemPropertyChangeEvent");
    }

    private static boolean readsLoadedColumn(MethodCallExpr getter, NameExpr receiver) {
        if (!(LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator variable)
                || !(variable.getInitializer().orElse(null) instanceof MethodCallExpr fetch)
                || !fetch.getNameAsString().equals("one") || Jmix.loadChain(fetch).isEmpty()
                || !(variable.getType() instanceof ClassOrInterfaceType type)
                || Types.isDeclaredInProject(getter)) {
            return false;
        }
        CompilationUnit unit = getter.findCompilationUnit().orElse(null);
        if (unit == null || !unit.containsData(BytecodeContracts.KEY)
                || !unchanged(variable, receiver)) {
            return false;
        }
        Optional<String> owner = Types.resolve(type).filter(resolved -> resolved.isReferenceType())
                .map(resolved -> resolved.asReferenceType().getQualifiedName())
                .or(() -> unit.getImports().stream()
                        .filter(item -> !item.isAsterisk() && !item.isStatic()
                                && item.getName().getIdentifier().equals(type.getNameAsString()))
                        .map(item -> item.getNameAsString()).findFirst());
        BytecodeContracts contracts = unit.getData(BytecodeContracts.KEY);
        return owner.filter(name -> contracts.readsRequiredColumn(name, getter.getNameAsString())).isPresent();
    }

    // Данные о столбце относятся к результату загрузки, пока ссылку не изменили и не передали другому коду.
    private static boolean unchanged(VariableDeclarator variable, NameExpr receiver) {
        return Nodes.enclosingCallable(receiver).filter(method -> method.findFirst(NameExpr.class, other ->
                other != receiver && other.getNameAsString().equals(variable.getNameAsString())
                        && other.getBegin().flatMap(begin -> receiver.getBegin().map(begin::isBefore)).orElse(true)
                        && LocalTypes.findDeclaration(other).orElse(null) == variable).isEmpty()).isPresent();
    }
}
