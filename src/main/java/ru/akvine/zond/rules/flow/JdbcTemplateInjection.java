package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.Types;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Для успешно созданного Spring-бина JdbcAccessor.afterPropertiesSet требует DataSource. */
public final class JdbcTemplateInjection {
    private static final String TEMPLATE = "org.springframework.jdbc.core.JdbcTemplate";
    private static final String ACCESSOR = "org.springframework.jdbc.support.JdbcAccessor";

    private final List<SourceFile> files;
    private final Set<String> constructed = new HashSet<>();
    private Boolean configured;

    public JdbcTemplateInjection(List<SourceFile> files) {
        this.files = files;
    }

    public boolean requiredDataSource(MethodCallExpr getter) {
        if (!getter.getNameAsString().equals("getDataSource") || !getter.getArguments().isEmpty()) {
            return false;
        }
        try {
            if (!(getter.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof VariableDeclarator field)
                    || !(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                    || !declaration.isFinal() || !declaration.isPrivate()
                    || !(declaration.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                    || owner.getConstructors().size() > 1 || !SpringBeans.isBean(owner)
                    || !SpringBeans.isInjectedField(declaration, owner) || !LibraryTypes.isType(field.getType(), TEMPLATE)
                    || Types.bytecodeMethod(getter).map(method -> method.declaringType().getQualifiedName())
                            .filter(ACCESSOR::equals).isEmpty()) {
                return false;
            }
            if (configured == null) {
                configured = factoriesSupplyDataSource();
            }
            return configured && !constructed.contains(owner.getNameAsString())
                    && owner.findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals("setDataSource"))
                            .isEmpty();
        } catch (RuntimeException | StackOverflowError unresolved) {
            return false;
        }
    }

    private boolean factoriesSupplyDataSource() {
        boolean found = false;
        for (SourceFile source : files) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                if (LocalTypes.typeName(method.getType()).equals("JdbcTemplate") && Annotations.has(method, "Bean")
                        && LibraryTypes.isType(method.getType(), TEMPLATE)) {
                    if (!directFactory(method)) {
                        return false;
                    }
                    found = true;
                }
            }
            for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
                constructed.add(creation.getType().getNameAsString());
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (call.getNameAsString().equals("setDataSource") && call.getArguments().size() == 1
                        && call.getArgument(0).isNullLiteralExpr()) {
                    return false;
                }
            }
        }
        return found;
    }

    private boolean directFactory(MethodDeclaration method) {
        if (method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1
                || !(method.getBody().get().getStatement(0) instanceof ReturnStmt result)
                || !(result.getExpression().orElse(null) instanceof ObjectCreationExpr creation)
                || !LibraryTypes.isType(creation.getType(), TEMPLATE) || creation.getAnonymousClassBody().isPresent()
                || creation.getArguments().size() != 1
                || !(LocalTypes.findDeclaration(creation.getArgument(0)).orElse(null) instanceof Parameter source)) {
            return false;
        }
        return source.getParentNode().orElse(null) == method && !Annotations.has(source, "Nullable")
                && LibraryTypes.isType(source.getType(), "javax.sql.DataSource");
    }
}
