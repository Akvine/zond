package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;

import java.util.List;
import java.util.Set;

/** Связывает конкретный JDBC-вызов с тестовой БД в памяти даже при наличии второго источника. */
public final class TestDataSources {
    private static final Set<String> SETUP = Set.of("Before", "BeforeEach", "BeforeAll", "BeforeClass");
    private static final Set<String> JDBC_HANDLES = Set.of("getConnection", "createStatement", "prepareStatement");
    private static final Set<String> CONFIGURATION = Set.of("setUrl", "setURL", "setDataSource", "setJdbcUrl");

    private TestDataSources() {
    }

    public static boolean inMemory(SourceFile file, Node sql) {
        if (!ExecutionSources.test(file) && !TestClasses.isInside(sql)) {
            return false;
        }
        MethodCallExpr call = sql.findAncestor(MethodCallExpr.class).orElse(null);
        return call != null && call.getScope().filter(scope -> followsSource(scope, file, 10)).isPresent();
    }

    private static boolean followsSource(Expression receiver, SourceFile file, int depth) {
        if (depth <= 0) {
            return false;
        }
        Expression current = Nodes.unwrap(receiver);
        if (current instanceof MethodCallExpr call && JDBC_HANDLES.contains(call.getNameAsString())) {
            return call.getScope().filter(scope -> followsSource(scope, file, depth - 1)).isPresent();
        }
        if (current instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()) {
            return constructed(creation, file, depth);
        }
        if (!(LocalTypes.findDeclaration(current).orElse(null) instanceof VariableDeclarator variable)) {
            return false;
        }
        List<MethodCallExpr> setters = file.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> CONFIGURATION.contains(call.getNameAsString()))
                .filter(call -> call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == variable).toList();
        if (!setters.isEmpty()) {
            return setters.size() == 1 && configuredH2(variable, setters.getFirst(), current);
        }
        if (variable.getInitializer().isPresent()) {
            if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                    ? !field.isFinal() : ConstantValues.isReassigned(variable)) {
                return false;
            }
            return followsSource(variable.getInitializer().get(), file, depth - 1);
        }
        if (!(variable.getParentNode().orElse(null) instanceof FieldDeclaration field) || !field.isPrivate()) {
            return false;
        }
        List<AssignExpr> assignments = file.nodesOf(AssignExpr.class).stream()
                .filter(write -> LocalTypes.findDeclaration(write.getTarget()).orElse(null) == variable).toList();
        return assignments.size() == 1
                && Nodes.enclosingCallable(assignments.getFirst()).orElse(null) instanceof MethodDeclaration method
                && Annotations.hasAny(method, SETUP)
                && followsSource(assignments.getFirst().getValue(), file, depth - 1);
    }

    private static boolean configuredH2(VariableDeclarator variable, MethodCallExpr setter, Expression use) {
        return variable.getInitializer().orElse(null) instanceof ObjectCreationExpr creation
                && creation.getAnonymousClassBody().isEmpty()
                && LibraryTypes.isType(creation.getType(), "org.h2.jdbcx.JdbcDataSource")
                && LocalTypes.stableLocal(use).isPresent()
                && setter.getNameAsString().equals("setURL") && setter.getArguments().size() == 1
                && setter.getEnd().isPresent() && use.getBegin().isPresent()
                && setter.getEnd().get().isBefore(use.getBegin().get()) && memoryUrl(setter.getArgument(0));
    }

    private static boolean constructed(ObjectCreationExpr creation, SourceFile file, int depth) {
        if (creation.getArguments().isEmpty()) {
            return false;
        }
        Expression source = creation.getArgument(0);
        if (LibraryTypes.isType(creation.getType(), "org.springframework.jdbc.datasource.DriverManagerDataSource")) {
            return memoryUrl(source);
        }
        if (LibraryTypes.isType(creation.getType(), "org.springframework.jdbc.core.JdbcTemplate")
                || LibraryTypes.isType(creation.getType(), "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate")
                || delegatesToFirstSource(creation)) {
            return followsSource(source, file, depth - 1);
        }
        return false;
    }

    private static boolean memoryUrl(Expression url) {
        Expression prefix = Nodes.unwrap(url);
        while (prefix instanceof BinaryExpr addition && addition.getOperator() == BinaryExpr.Operator.PLUS) {
            prefix = Nodes.unwrap(addition.getLeft());
        }
        if (!prefix.isStringLiteralExpr()) {
            return false;
        }
        String text = prefix.asStringLiteralExpr().asString();
        return text.startsWith("jdbc:h2:mem:") || text.startsWith("jdbc:hsqldb:mem:")
                || text.startsWith("jdbc:derby:memory:") || text.equals("jdbc:sqlite::memory:");
    }

    private static boolean delegatesToFirstSource(ObjectCreationExpr creation) {
        String name = creation.getType().getNameWithScope();
        if (!(ProjectDeclarations.of(creation).find(name, creation).orElse(null)
                instanceof ClassOrInterfaceDeclaration proxy) || proxy.getConstructors().size() != 1) {
            return false;
        }
        ConstructorDeclaration constructor = proxy.getConstructors().getFirst();
        if (constructor.getParameters().size() != creation.getArguments().size()) {
            return false;
        }
        for (AssignExpr write : constructor.getBody().findAll(AssignExpr.class)) {
            if (LocalTypes.findDeclaration(write.getValue()).orElse(null) == constructor.getParameter(0)
                    && LocalTypes.findDeclaration(write.getTarget()).orElse(null) instanceof VariableDeclarator delegate
                    && delegate.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal()) {
                return proxy.getMethodsByName("getConnection").stream().filter(method -> method.getParameters().isEmpty())
                        .anyMatch(method -> delegates(method, delegate));
            }
        }
        return false;
    }

    private static boolean delegates(MethodDeclaration method, VariableDeclarator delegate) {
        if (method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1
                || !method.getBody().get().getStatement(0).isReturnStmt()) {
            return false;
        }
        Expression result = method.getBody().get().getStatement(0).asReturnStmt().getExpression().orElse(null);
        if (result instanceof ObjectCreationExpr wrapper && !wrapper.getArguments().isEmpty()) {
            result = wrapper.getArgument(0);
        }
        return result instanceof MethodCallExpr call && call.getNameAsString().equals("getConnection")
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == delegate;
    }
}
