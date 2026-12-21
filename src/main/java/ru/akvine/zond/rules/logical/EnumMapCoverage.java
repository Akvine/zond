package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class EnumMapCoverage {
    private EnumMapCoverage() {
    }

    // У фабрик JDK ни один ключ не связан с null. Если перечислены все константы
    // именно этого enum, то при нормальном возврате get значение всегда существует.
    public static boolean coversEnum(MethodCallExpr get) {
        Node variable = get.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        if (!(variable instanceof VariableDeclarator v)) {
            return false;
        }
        if (v.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            if (!field.isFinal()) {
                return false;
            }
        } else if (ConstantValues.isReassigned(v)) {
            return false;
        }
        if (v.getInitializer().isPresent()) {
            return exhaustive(v.getInitializer().get(), get.getArgument(0));
        }
        if (!(v.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isStatic()
                || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || owner.getConstructors().isEmpty()) {
            return false;
        }
        // Пустое final-поле должно быть заполнено во всех конструкторах.
        for (ConstructorDeclaration constructor : owner.getConstructors()) {
            boolean initialized = constructor.getBody().getStatements().stream()
                    .filter(Statement::isExpressionStmt)
                    .map(statement -> statement.asExpressionStmt().getExpression())
                    .filter(AssignExpr.class::isInstance).map(AssignExpr.class::cast)
                    .anyMatch(assignment -> assignment.getOperator() == AssignExpr.Operator.ASSIGN
                            && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == v
                            && exhaustive(assignment.getValue(), get.getArgument(0)));
            if (!initialized) {
                return false;
            }
        }
        return true;
    }

    private static boolean exhaustive(Expression initializer, Expression keyExpression) {
        if (!(Nodes.unwrap(initializer) instanceof MethodCallExpr factory)
                || !isMapFactory(factory, "of", "ofEntries")) {
            return false;
        }
        TypeDeclaration<?> type = Types.projectType(keyExpression)
                .or(() -> LocalTypes.typeOf(keyExpression)
                        .flatMap(name -> ProjectDeclarations.of(keyExpression).find(name, keyExpression)))
                .orElse(null);
        if (!(type instanceof EnumDeclaration enumeration)
                || enumeration.getEntries().isEmpty()) {
            return false;
        }
        boolean entries = "ofEntries".equals(factory.getNameAsString());
        int stride = entries ? 1 : 2;
        if (factory.getArguments().size() != stride * enumeration.getEntries().size()) {
            return false;
        }
        Set<String> missing = new HashSet<>();
        enumeration.getEntries().forEach(e -> missing.add(e.getNameAsString()));
        for (int i = 0; i < factory.getArguments().size(); i += stride) {
            Expression key = Nodes.unwrap(factory.getArgument(i));
            if (entries) {
                if (!(key instanceof MethodCallExpr entry)
                        || entry.getArguments().size() != 2
                        || !isMapFactory(entry, "entry")) {
                    return false;
                }
                key = Nodes.unwrap(entry.getArgument(0));
            }
            if (!(key instanceof FieldAccessExpr access)
                    || !missing.remove(access.getNameAsString())
                    || !(access.getScope() instanceof NameExpr owner)
                    || LocalTypes.findDeclaration(owner).isPresent()
                    || Types.resolveTypeName(owner).flatMap(Types::projectType)
                            .or(() -> ProjectDeclarations.of(owner).find(owner.getNameAsString(), owner))
                            .orElse(null) != enumeration) {
                return false;
            }
        }
        return missing.isEmpty();
    }

    private static boolean isMapFactory(MethodCallExpr call, String... names) {
        if (!List.of(names).contains(call.getNameAsString())) {
            return false;
        }
        return MethodCalls.isStaticCallOn(call, "java.util.Map");
    }
}
