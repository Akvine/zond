package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.DerivedQueries;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Один SELECT базового JDBC-репозитория. Подкласс передаёт таблицу, проекцию и RowMapper через super(...). */
public final class JdbcStreamKeys {
    private static final Set<String> TEMPLATES = Set.of("JdbcTemplate", "NamedParameterJdbcTemplate");
    private static final Set<String> SELECT_STEPS = Set.of("where", "orderBy", "limit", "offset");
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z_]\\w*");
    private static final Pattern COMBINED = Pattern.compile("(?i)\\b(join|union|intersect|except|from|select)\\b|;");
    private final ProjectClasses classes;
    private final ClassOrInterfaceDeclaration base;
    private final ConstructorDeclaration constructor;
    private final ExplicitConstructorInvocationStmt invocation;

    private JdbcStreamKeys(ProjectClasses classes, ClassOrInterfaceDeclaration base,
                           ConstructorDeclaration constructor, ExplicitConstructorInvocationStmt invocation) {
        this.classes = classes;
        this.base = base;
        this.constructor = constructor;
        this.invocation = invocation;
    }

    public static boolean proves(ScanContext context, MethodCallExpr call, String property) {
        ProjectClasses classes = DerivedQueries.EntityFields.of(context).classes();
        ClassOrInterfaceDeclaration repository = call.getScope().flatMap(LocalTypes::typeOf).flatMap(classes::find).orElse(null);
        if (repository == null || repository.isInterface() || repository.getConstructors().size() != 1
                || !repository.getMethodsByName(call.getNameAsString()).isEmpty()) {
            return false;
        }
        ClassOrInterfaceDeclaration parent = classes.parent(repository).orElse(null);
        if (parent == null || parent.getConstructors().size() != 1) {
            return false;
        }
        ConstructorDeclaration constructor = parent.getConstructors().getFirst();
        ExplicitConstructorInvocationStmt invocation = repository.getConstructors().getFirst().getBody()
                .findFirst(ExplicitConstructorInvocationStmt.class, statement -> !statement.isThis()).orElse(null);
        if (invocation == null || invocation.getArguments().size() != constructor.getParameters().size()) {
            return false;
        }
        MethodDeclaration method = MethodCalls.findCallee(call, parent).orElse(null);
        if (method == null) {
            return false;
        }
        JdbcStreamKeys binding = new JdbcStreamKeys(classes, parent, constructor, invocation);
        return binding.uniqueSelection(context, method, property);
    }

    private boolean uniqueSelection(ScanContext context, MethodDeclaration method, String property) {
        List<Expression> results = method.findAll(ReturnStmt.class).stream()
                .flatMap(result -> result.getExpression().stream()).map(Nodes::unwrap)
                .filter(result -> !isEmptyList(result)).toList();
        if (results.size() != 1 || !(results.getFirst() instanceof MethodCallExpr query)
                || !query.getNameAsString().equals("query") || query.getArguments().size() < 2
                || query.getScope().flatMap(LocalTypes::typeOf).filter(TEMPLATES::contains).isEmpty()) {
            return false;
        }
        MethodCallExpr from = selection(query.getArgument(0)).orElse(null);
        if (from == null || from.getArguments().size() != 1
                || !(from.getScope().orElse(null) instanceof MethodCallExpr select)
                || !select.getNameAsString().equals("select") || select.getArguments().size() != 1) {
            return false;
        }
        String tableName = argument(from.getArgument(0)).filter(Expression::isStringLiteralExpr)
                .map(value -> value.asStringLiteralExpr().asString()).orElse(null);
        Expression mapper = argument(query.getArgument(query.getArguments().size() - 1)).orElse(null);
        if (tableName == null || !IDENTIFIER.matcher(tableName).matches() || mapper == null) {
            return false;
        }
        DbSchema.Table table = DbSchema.of(context).visibleFrom(invocation).findDeclaredTable(tableName).orElse(null);
        if (table == null) {
            return false;
        }
        String column = keyColumn(mapper, property, table).orElse(null);
        return column != null && table.guaranteesDistinct(List.of(column))
                && argument(select.getArgument(0)).flatMap(LocalTypes::findInitializer)
                .filter(Expression::isArrayInitializerExpr)
                .filter(array -> projected(array.asArrayInitializerExpr().getValues(), column)).isPresent();
    }

    private boolean isEmptyList(Expression result) {
        return result instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && call.getNameAsString().equals("of") && MethodCalls.isStaticCallOn(call, "java.util.List");
    }

    private boolean projected(List<Expression> columns, String column) {
        return columns.stream().allMatch(item -> item.isStringLiteralExpr()
                && IDENTIFIER.matcher(item.asStringLiteralExpr().asString()).matches())
                && columns.stream().anyMatch(item -> item.asStringLiteralExpr().asString().equalsIgnoreCase(column));
    }

    private Optional<MethodCallExpr> selection(Expression sql) {
        Expression value = LocalTypes.stableLocal(sql).flatMap(VariableDeclarator::getInitializer).orElse(sql);
        if (!(value instanceof MethodCallExpr build) || !build.getNameAsString().equals("build")) {
            return Optional.empty();
        }
        Expression current = build.getScope().orElse(null);
        while (current instanceof MethodCallExpr step && SELECT_STEPS.contains(step.getNameAsString())) {
            if (step.getArguments().stream().anyMatch(arg -> !arg.isStringLiteralExpr()
                    || COMBINED.matcher(arg.asStringLiteralExpr().asString()).find())) {
                return Optional.empty();
            }
            current = step.getScope().orElse(null);
        }
        if (current instanceof MethodCallExpr factory && factory.getScope().isEmpty() && factory.getArguments().isEmpty()) {
            return MethodCalls.findCallee(factory, base).flatMap(this::singleReturn)
                    .filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                    .filter(method -> method.getNameAsString().equals("from"));
        }
        return Optional.empty();
    }

    private Optional<Expression> singleReturn(MethodDeclaration method) {
        return method.getBody().filter(body -> body.getStatements().size() == 1)
                .map(body -> body.getStatement(0)).filter(ReturnStmt.class::isInstance)
                .map(ReturnStmt.class::cast).flatMap(ReturnStmt::getExpression);
    }

    private Optional<Expression> argument(Expression field) {
        if (!field.isNameExpr() || LocalTypes.findField(field, field.asNameExpr().getNameAsString())
                .flatMap(VariableDeclarator::getParentNode).filter(owner -> owner instanceof
                        com.github.javaparser.ast.body.FieldDeclaration member && member.isFinal()).isEmpty()) {
            return Optional.empty();
        }
        for (AssignExpr assign : constructor.findAll(AssignExpr.class)) {
            if (assign.getTarget() instanceof FieldAccessExpr target && target.getScope().isThisExpr()
                    && target.getNameAsString().equals(field.asNameExpr().getNameAsString())
                    && assign.getValue().isNameExpr()) {
                for (int i = 0; i < constructor.getParameters().size(); i++) {
                    if (constructor.getParameter(i).getNameAsString().equals(assign.getValue().asNameExpr().getNameAsString())) {
                        return Optional.of(invocation.getArgument(i));
                    }
                }
            }
        }
        return Optional.empty();
    }

    private Optional<String> keyColumn(Expression mapper, String property, DbSchema.Table table) {
        if (!(mapper instanceof FieldAccessExpr instance)) {
            return Optional.empty();
        }
        ClassOrInterfaceDeclaration owner = classes.find(instance.getScope().toString()).orElse(null);
        if (owner == null || owner.getMethodsByName("mapRow").size() != 1
                || owner.getFieldByName(instance.getNameAsString()).filter(field -> field.isStatic() && field.isFinal())
                .filter(field -> field.getVariable(0).getInitializer().orElse(null) instanceof ObjectCreationExpr init
                        && init.getType().getNameAsString().equals(owner.getNameAsString())).isEmpty()) {
            return Optional.empty();
        }
        MethodDeclaration method = owner.getMethodsByName("mapRow").getFirst();
        if (method.getParameters().size() != 2 || !method.getParameter(0).getTypeAsString().equals("ResultSet")) {
            return Optional.empty();
        }
        Expression result = singleReturn(method).orElse(null);
        String setter = "set" + Character.toUpperCase(property.charAt(0)) + property.substring(1);
        String column = null;
        while (result instanceof MethodCallExpr step && step.getNameAsString().startsWith("set")
                && step.getArguments().size() == 1) {
            if (step.getNameAsString().equals(setter)) {
                if (column != null || !(step.getArgument(0) instanceof MethodCallExpr read)
                        || !read.getScope().filter(Expression::isNameExpr)
                        .filter(scope -> scope.asNameExpr().getNameAsString().equals(method.getParameter(0).getNameAsString())).isPresent()
                        || read.getArguments().size() != 1 || !read.getArgument(0).isStringLiteralExpr()) {
                    return Optional.empty();
                }
                column = read.getArgument(0).asStringLiteralExpr().asString();
                if (table.findDeclaredColumn(column).filter(field -> faithfulRead(field, read.getNameAsString())).isEmpty()) {
                    return Optional.empty();
                }
            }
            result = step.getScope().orElse(null);
        }
        if (!(result instanceof ObjectCreationExpr entity)
                || classes.resolve(entity.getType()).filter(type -> DirectProperties.simpleAccessors(type, property)).isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(column);
    }

    private boolean faithfulRead(DbSchema.Column field, String getter) {
        return switch (field.type().toLowerCase(Locale.ROOT)) {
            case "integer", "int", "int4", "smallint" -> getter.equals("getInt") || getter.equals("getLong");
            case "bigint", "int8" -> getter.equals("getLong");
            default -> false;
        };
    }
}
