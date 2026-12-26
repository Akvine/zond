package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/** Контракт Spring JDBC: во втором аргументе setValues передаётся либо индекс с нуля, либо сама строка. */
public record JdbcBatchSetter(Node site, Statement body, Parameter statement, Parameter row,
                              boolean indexed, OptionalInt size) {
    private static final String INDEXED = "BatchPreparedStatementSetter";
    private static final String PARAMETERIZED = "ParameterizedPreparedStatementSetter";

    public static Optional<JdbcBatchSetter> of(MethodCallExpr batch) {
        int arity = batch.getArguments().size();
        if (arity != 2 && arity != 4 || batch.getScope().filter(JdbcBatches::isNamedTemplate).isPresent()) {
            return Optional.empty();
        }
        Expression source = JdbcBatchRows.initial(batch.getArgument(arity - 1));
        if (source.findCompilationUnit().orElse(null) != batch.findCompilationUnit().orElse(null)) {
            return Optional.empty();
        }
        if (arity == 4 && source instanceof LambdaExpr lambda && lambda.getParameters().size() == 2) {
            return Optional.of(new JdbcBatchSetter(lambda, lambda.getBody(), lambda.getParameter(0),
                    lambda.getParameter(1), false, OptionalInt.empty()));
        }
        if (!(source instanceof ObjectCreationExpr object) || object.getAnonymousClassBody().isEmpty()) {
            return Optional.empty();
        }
        String expected = arity == 2 ? INDEXED : PARAMETERIZED;
        if (!expected.equals(object.getType().getNameAsString())
                || !JdbcReceivers.contract(object, expected, "org.springframework.jdbc.core." + expected)) {
            return Optional.empty();
        }
        return fromMethods(object.getAnonymousClassBody().get(), arity == 2);
    }

    private static Optional<JdbcBatchSetter> fromMethods(List<BodyDeclaration<?>> members, boolean indexed) {
        MethodDeclaration setter = null;
        OptionalInt size = OptionalInt.empty();
        for (BodyDeclaration<?> member : members) {
            if (!(member instanceof MethodDeclaration method) || !method.isPublic() || method.isStatic()
                    || method.getBody().isEmpty()) {
                continue;
            }
            if (indexed && method.getNameAsString().equals("getBatchSize") && method.getParameters().isEmpty()
                    && method.getType().asString().equals("int")) {
                size = constantSize(method.getBody().get());
            }
            if (method.getNameAsString().equals("setValues") && method.getParameters().size() == 2
                    && method.getType().isVoidType() && isStatement(method.getParameter(0))
                    && (!indexed || method.getParameter(1).getType().asString().equals("int"))) {
                if (setter != null) {
                    return Optional.empty();
                }
                setter = method;
            }
        }
        if (setter == null) {
            return Optional.empty();
        }
        return Optional.of(new JdbcBatchSetter(setter, setter.getBody().orElseThrow(), setter.getParameter(0),
                setter.getParameter(1), indexed, size));
    }

    private static boolean isStatement(Parameter parameter) {
        String type = parameter.getType().asString();
        return type.equals("PreparedStatement") || type.equals("java.sql.PreparedStatement");
    }

    private static OptionalInt constantSize(BlockStmt body) {
        if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt result)) {
            return OptionalInt.empty();
        }
        Long size = result.getExpression().map(ConstantOperations::number).orElse(null);
        return size != null && size <= Integer.MAX_VALUE && size >= Integer.MIN_VALUE
                ? OptionalInt.of((int) Math.max(0, size)) : OptionalInt.empty();
    }
}
