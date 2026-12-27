package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryConstants;

import java.util.List;
import java.util.Set;

public final class NumericSources {
    private static final Set<String> COUNTS = Set.of("QUEUE_MESSAGE_COUNT", "QUEUE_CONSUMER_COUNT");
    private final CallGraph.Incoming incoming;

    public NumericSources(List<SourceFile> files) {
        this.incoming = CallGraph.incoming(files);
    }

    public boolean safeOrIntended(MethodCallExpr parse) {
        if (parse.getArguments().size() != 1) {
            return false;
        }
        Expression value = NumericText.initial(parse.getArgument(0));
        if (value instanceof MethodCallExpr call) {
            return counter(call, parse) || randomDigits(call, parse);
        }
        return finiteParser(parse);
    }

    private boolean randomDigits(MethodCallExpr source, MethodCallExpr parse) {
        if (!source.getNameAsString().equals("randomNumeric") || source.getArguments().size() != 1
                || !MethodCalls.isStaticCallOn(source, "org.apache.commons.lang3.RandomStringUtils")) {
            return false;
        }
        int width = NumericText.safeDigits(parse);
        Expression length = source.getArgument(0);
        if (safeLength(length, width)) {
            return true;
        }
        if (!(LocalTypes.findDeclaration(length).orElse(null) instanceof Parameter parameter)
                || ConstantValues.isReassigned(parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
            return false;
        }
        int index = method.getParameters().indexOf(parameter);
        List<CallGraph.Call> callers = incoming.uniqueCallsTo(method);
        return !callers.isEmpty() && index >= 0 && callers.stream().allMatch(call ->
                call.site().getArguments().size() > index && safeLength(call.site().getArgument(index), width));
    }

    private static boolean safeLength(Expression value, int width) {
        Long length = ConstantOperations.number(value);
        if (length == null) {
            length = QueryConstants.variable(value).filter(QueryConstants::stable)
                    .flatMap(VariableDeclarator::getInitializer).map(ConstantOperations::number).orElse(null);
        }
        return length != null && length > 0 && length <= width;
    }

    private static boolean counter(MethodCallExpr value, MethodCallExpr parse) {
        if (NumericText.safeDigits(parse) < 9 || !value.getNameAsString().equals("toString")
                || !value.getArguments().isEmpty() || !(value.getScope().orElse(null) instanceof MethodCallExpr get)
                || !get.getNameAsString().equals("get") || get.getArguments().size() != 1
                || NumericText.literal(get.getArgument(0)).filter(COUNTS::contains).isEmpty()
                || get.getScope().isEmpty()) {
            return false;
        }
        Expression receiver = Nodes.unwrap(get.getScope().get());
        if (!(NumericText.initial(receiver) instanceof MethodCallExpr properties)
                || !properties.getNameAsString().equals("getQueueProperties")
                || properties.getScope().flatMap(LocalTypes::typeOf).filter("RabbitAdmin"::equals).isEmpty()
                || properties.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> item.getNameAsString().equals("org.springframework.amqp.rabbit.core.RabbitAdmin"))) {
            return false;
        }
        if (receiver == properties) {
            return true;
        }
        VariableDeclarator local = LocalTypes.stableLocal(receiver).orElse(null);
        return local != null && Evidence.method(value).stream().flatMap(method -> method.findAll(MethodCallExpr.class).stream())
                .filter(site -> Evidence.between(properties, site, value))
                .noneMatch(site -> Evidence.uses(site, local.getNameAsString()));
    }

    // Парсер расширяет контракт JDK: для NaN и бесконечности он сам бросает то же исключение.
    private static boolean finiteParser(MethodCallExpr parse) {
        if (!(parse.getParentNode().orElse(null) instanceof VariableDeclarator result)
                || !(LocalTypes.findDeclaration(parse.getArgument(0)).orElse(null) instanceof Parameter)
                || !(NumberParsers.kind(parse).equals("parseFloat") || NumberParsers.kind(parse).equals("parseDouble"))) {
            return false;
        }
        MethodDeclaration method = Evidence.method(parse).orElse(null);
        if (method == null || method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 2
                || !method.getBody().get().getStatement(1).isIfStmt()) {
            return false;
        }
        IfStmt branch = method.getBody().get().getStatement(1).asIfStmt();
        if (!(branch.getCondition() instanceof MethodCallExpr check) || !check.getNameAsString().equals("isFinite")
                || check.getArguments().size() != 1 || LocalTypes.findDeclaration(check.getArgument(0)).orElse(null) != result
                || !MethodCalls.isStaticCallOn(check, NumberParsers.kind(parse).equals("parseFloat")
                ? "java.lang.Float" : "java.lang.Double")) {
            return false;
        }
        return branch.getElseStmt().stream().flatMap(body -> body.findAll(ThrowStmt.class).stream())
                .map(ThrowStmt::getExpression).filter(Expression::isObjectCreationExpr)
                .anyMatch(error -> error.asObjectCreationExpr().getType().getNameAsString().equals("NumberFormatException"));
    }
}
