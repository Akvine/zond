package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.JmixScreenDescriptors;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.Jmix;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Зарезервированный элемент списка, созданный загрузчиком и используемый как запасное значение для findFirst(). */
public final class JmixChoiceDefaults {
    private JmixChoiceDefaults() {
    }

    public static boolean hasValue(Expression expression, XmlElement choice) {
        String loader = JmixScreenDescriptors.of(expression)
                .flatMap(screen -> screen.component(choice.attribute("optionsContainer"), "collection"))
                .flatMap(container -> container.child("loader")).map(element -> element.attribute("id")).orElse("");
        if (loader.isEmpty() || !(expression instanceof NameExpr name)) {
            return false;
        }
        Expression assignment = LocalTypes.stableLocal(name).flatMap(VariableDeclarator::getInitializer).orElse(name);
        if (assignment instanceof MethodCallExpr call) {
            if (call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
                return false;
            }
            MethodDeclaration lookup = call.findAncestor(TypeDeclaration.class)
                    .flatMap(owner -> MethodCalls.findCallee(call, owner)).orElse(null);
            if (lookup == null || !lookup.isPrivate()) {
                return false;
            }
            List<ReturnStmt> results = lookup.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, lookup));
            if (results.size() != 1 || !(results.getFirst().getExpression().orElse(null) instanceof MethodCallExpr fallback)
                    || !fallback.getNameAsString().equals("orElse") || fallback.getArguments().size() != 1
                    || !(fallback.getScope().orElse(null) instanceof MethodCallExpr find)
                    || !find.getNameAsString().equals("findFirst") || !find.getArguments().isEmpty()
                    || find.findFirst(MethodCallExpr.class, stream -> stream.getNameAsString().equals("stream")
                            && stream.getArguments().isEmpty()).isEmpty()) {
                return false;
            }
            assignment = fallback.getArgument(0);
        }
        return LocalTypes.findDeclaration(assignment).orElse(null) instanceof VariableDeclarator field
                && fromLoader(field, loader);
    }

    private static boolean fromLoader(VariableDeclarator field, String id) {
        if (!(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration) || !declaration.isPrivate()
                || declaration.isStatic() || field.getInitializer().isPresent()
                || !(declaration.getParentNode().orElse(null) instanceof TypeDeclaration<?> controller)) {
            return false;
        }
        List<AssignExpr> assignments = controller.findAll(AssignExpr.class,
                assign -> LocalTypes.findDeclaration(assign.getTarget()).orElse(null) == field);
        if (assignments.size() != 1 || !(assignments.getFirst().getValue() instanceof MethodCallExpr factory)
                || !Jmix.isDataManagerCall(factory, Set.of("create"))
                || !(Nodes.enclosingCallable(factory).orElse(null) instanceof MethodDeclaration create)
                || !create.isPrivate() || create.getBody().isEmpty()) {
            return false;
        }
        List<Statement> statements = create.getBody().get().getStatements();
        if (statements.isEmpty() || !statements.getFirst().isAncestorOf(factory)
                || !(statements.getLast() instanceof ReturnStmt result)
                || !(result.getExpression().orElse(null) instanceof MethodCallExpr list)
                || !list.getNameAsString().equals("of") || !MethodCalls.isStaticCallOn(list, "java.util.List")
                || list.getArguments().stream().noneMatch(value -> LocalTypes.findDeclaration(value).orElse(null) == field)) {
            return false;
        }
        return ControllerUses.of(create).calls(create.getNameAsString()).stream().anyMatch(call ->
                Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration delegate
                        && id.equals(JmixComponentContracts.annotationValue(delegate, "Install", "to"))
                        && delegate.getBody().filter(body -> !body.getStatements().isEmpty()
                                && body.getStatement(0).isExpressionStmt() && body.getStatement(0).isAncestorOf(call))
                                .isPresent());
    }
}
