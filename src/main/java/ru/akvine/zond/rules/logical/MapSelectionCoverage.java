package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Ключи второго прохода выбираются из первого, где значение уже прочитано или обязательно записано. */
public final class MapSelectionCoverage {
    private MapSelectionCoverage() {
    }

    public static boolean contains(MethodCallExpr get) {
        if (!(get.getArgument(0) instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter key)
                || !(key.getParentNode().orElse(null) instanceof LambdaExpr read)
                || !(Nodes.enclosingCallable(get).orElse(null) instanceof MethodDeclaration consumer)
                || !consumer.isPrivate() || !iterates(consumer, read)
                || !(read.getParentNode().orElse(null) instanceof MethodCallExpr each)
                || !(each.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof Parameter selected)
                || read.getParameter(0) != key || !unchanged(key, read)
                || MapPassIntegrity.references(consumer, selected).size() != 1) {
            return false;
        }
        MapProperty property = get.getScope().flatMap(MapProperty::read).orElse(null);
        if (property == null || !(property.receiver() instanceof Parameter records)
                || !stableMap(property) || !MapPassIntegrity.onlyReads(records, null)) {
            return false;
        }
        MapPassSequence sequence = MapPassSequence.before(consumer, selected, records).orElse(null);
        if (sequence == null) {
            return false;
        }
        List<NameExpr> selections = MapPassIntegrity.references(sequence.populate(), sequence.selected());
        LambdaExpr write = selections.size() == 1 ? selections.getFirst().findAncestor(LambdaExpr.class).orElse(null) : null;
        if (selections.size() != 1 || !(selections.getFirst().getParentNode().orElse(null) instanceof MethodCallExpr put)
                || put.getScope().orElse(null) != selections.getFirst() || !put.getNameAsString().equals("put")
                || put.getArguments().size() != 2 || write == null
                || !iterates(sequence.populate(), write) || !unchanged(write.getParameter(0), write)
                || LocalTypes.findDeclaration(put.getArgument(0)).orElse(null) != write.getParameter(0)
                || !(write.getParentNode().orElse(null) instanceof MethodCallExpr pass)
                || !(pass.getScope().orElse(null) instanceof MethodCallExpr source)) {
            return false;
        }
        MapProperty input = MapProperty.read(source).orElse(null);
        if (input == null || !stableMap(input) || !(input.receiver() instanceof Parameter original)
                || !MapPassIntegrity.onlyReads(original, source)) {
            return false;
        }
        if (original == sequence.records()) {
            return input.field() == property.field() && readsEveryValue(write);
        }
        return alwaysWrites(write, sequence, property);
    }

    private static boolean stableMap(MapProperty property) {
        return property.field().getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal()
                && property.field().getInitializer().orElse(null) instanceof ObjectCreationExpr init
                && init.getAnonymousClassBody().isEmpty() && init.getArguments().isEmpty()
                && (LibraryTypes.isType(init.getType(), "java.util.HashMap")
                || LibraryTypes.isType(init.getType(), "java.util.LinkedHashMap"));
    }

    private static boolean iterates(MethodDeclaration method, LambdaExpr lambda) {
        if (lambda.getParameters().size() != 2 || !lambda.getBody().isBlockStmt()
                || !(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("forEach") || call.getArguments().size() != 1
                || method.getBody().isEmpty()) {
            return false;
        }
        List<Statement> statements = method.getBody().get().getStatements();
        return statements.size() == 1 && statements.getFirst().isExpressionStmt()
                && statements.getFirst().asExpressionStmt().getExpression() == call
                && lambda.getBody().findFirst(ReturnStmt.class,
                exit -> exit.findAncestor(LambdaExpr.class).orElse(null) == lambda).isEmpty();
    }

    private static boolean unchanged(Parameter key, LambdaExpr body) {
        return body.findFirst(AssignExpr.class,
                assignment -> LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == key).isEmpty();
    }

    private static boolean readsEveryValue(LambdaExpr write) {
        Parameter value = write.getParameter(1);
        if (!unchanged(value, write)) {
            return false;
        }
        for (Statement statement : write.getBody().asBlockStmt().getStatements()) {
            if (statement.isExpressionStmt()) {
                Expression receiver = statement.asExpressionStmt().getExpression();
                while (receiver instanceof MethodCallExpr call && call.getScope().isPresent()) {
                    receiver = call.getScope().get();
                    if (LocalTypes.findDeclaration(receiver).orElse(null) == value) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean alwaysWrites(LambdaExpr write, MapPassSequence sequence, MapProperty property) {
        List<NameExpr> uses = MapPassIntegrity.references(sequence.populate(), sequence.records());
        if (uses.size() != 1 || !(uses.getFirst().getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getScope().orElse(null) != uses.getFirst() || call.getArguments().size() != 2
                || LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) != write.getParameter(0)
                || !MapPassIntegrity.forwardsPut(call, property)) {
            return false;
        }
        BlockStmt body = write.getBody().asBlockStmt();
        Expression value = call.getArgument(1);
        return body.getStatements().stream().anyMatch(statement -> statement.isExpressionStmt()
                && statement.asExpressionStmt().getExpression() == call)
                && (value.isObjectCreationExpr() || LocalTypes.stableLocal(value)
                .filter(variable -> Nodes.isInside(variable, body))
                .flatMap(variable -> variable.getInitializer()).filter(Expression::isObjectCreationExpr).isPresent());
    }
}
