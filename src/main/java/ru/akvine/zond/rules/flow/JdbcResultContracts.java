package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.Types;

import java.util.Set;

/** Уточняет контракт @Nullable только у соответствующей перегрузки Spring JDBC. */
public final class JdbcResultContracts {
    private static final Set<String> TEMPLATES = Set.of(
            "org.springframework.jdbc.core.JdbcTemplate",
            "org.springframework.jdbc.core.JdbcOperations",
            "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate",
            "org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations");
    private static final Set<String> CLOCKS = Set.of("current_timestamp", "current_date", "current_time");
    private static final String EXTRACTOR = "org.springframework.jdbc.core.ResultSetExtractor";

    private JdbcResultContracts() {
    }

    public static boolean nonNull(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (!(name.equals("query") || name.equals("queryForObject")) || call.getArguments().size() < 2) {
            return false;
        }
        try {
            if (Types.bytecodeMethod(call).map(method -> method.declaringType().getQualifiedName())
                    .filter(TEMPLATES::contains).isEmpty()) {
                return false;
            }
            if (name.equals("queryForObject")) {
                return clockProjection(call);
            }
            Expression argument = Nodes.unwrap(call.getArguments().getLast().orElseThrow());
            return JdbcCallbackContracts.nonNullExtractor(argument) || namedExtractor(argument);
        } catch (RuntimeException | StackOverflowError unresolved) {
            // Отсутствие транзитивного типа в classpath не отменяет контракт @Nullable.
            return false;
        }
    }

    // Пустая выборка и несколько строк приводят к исключению. В единственной строке
    // CURRENT_TIMESTAMP не может дать SQL NULL. UNION и произвольные выражения оставляем неизвестными.
    private static boolean clockProjection(MethodCallExpr call) {
        if (call.getArguments().size() != 2 || !call.getArgument(1).isClassExpr()
                || !call.getArgument(0).isStringLiteralExpr()) {
            return false;
        }
        SqlTokens sql = SqlTokens.parse(call.getArgument(0).asStringLiteralExpr().asString());
        if (!sql.is(0, "select") || !CLOCKS.contains(sql.symbol(1))) {
            return false;
        }
        int end = sql.size();
        if (sql.is(end - 1, ";")) {
            end--;
        }
        return end == 2 || sql.is(2, "from") && sql.identifier(3) && sql.qualifiedNameEnd(3) == end - 1;
    }

    private static boolean namedExtractor(Expression value) {
        ObjectCreationExpr instance = null;
        if (value instanceof ObjectCreationExpr creation) {
            instance = creation;
        } else if (value instanceof FieldAccessExpr field && field.getScope() instanceof NameExpr name
                && LocalTypes.findDeclaration(name).isEmpty()) {
            ClassOrInterfaceDeclaration owner = Types.resolveTypeName(name).flatMap(Types::projectType)
                    .filter(ClassOrInterfaceDeclaration.class::isInstance)
                    .map(ClassOrInterfaceDeclaration.class::cast).orElse(null);
            if (owner == null) {
                return false;
            }
            FieldDeclaration declaration = owner.getFieldByName(field.getNameAsString()).orElse(null);
            if (declaration == null || !declaration.isStatic() || !declaration.isFinal()) {
                return false;
            }
            instance = declaration.getVariables().stream()
                    .filter(variable -> variable.getNameAsString().equals(field.getNameAsString()))
                    .findFirst().flatMap(VariableDeclarator::getInitializer)
                    .filter(ObjectCreationExpr.class::isInstance).map(ObjectCreationExpr.class::cast).orElse(null);
        }
        if (instance == null || instance.getAnonymousClassBody().isPresent()) {
            return false;
        }
        ClassOrInterfaceDeclaration implementation = Types.projectType(instance)
                .filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast).orElse(null);
        if (implementation == null || implementation.getImplementedTypes().stream()
                .noneMatch(type -> Types.resolve(type).filter(t -> t.isReferenceType()
                        && EXTRACTOR.equals(t.asReferenceType().getQualifiedName())).isPresent())) {
            return false;
        }
        return implementation.getMethodsByName("extractData").size() == 1
                && returnsValue(implementation.getMethodsByName("extractData").getFirst());
    }

    private static boolean returnsValue(MethodDeclaration method) {
        return !method.isStatic() && method.getParameters().size() == 1 && method.getBody().isPresent()
                && JdbcCallbackContracts.allReturnsNonNull(method, method.getBody().get());
    }
}
