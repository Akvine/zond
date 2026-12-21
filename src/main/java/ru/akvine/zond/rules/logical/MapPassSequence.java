package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Два последовательных приватных прохода с общим набором параметров и свежей картой отложенных ключей. */
public record MapPassSequence(MethodDeclaration populate, Parameter selected, Parameter records) {
    private static final Set<String> EMPTY_MAPS = Set.of("java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap");

    public static Optional<MapPassSequence> before(MethodDeclaration consume, Parameter selected, Parameter records) {
        if (!consume.isPrivate() || consume.getBody().isEmpty() || selected == records
                || !(consume.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner.getMethodsByName(consume.getNameAsString()).size() != 1
                || owner.findFirst(MethodReferenceExpr.class,
                reference -> reference.getIdentifier().equals(consume.getNameAsString())).isPresent()) {
            return Optional.empty();
        }
        List<MethodCallExpr> calls = owner.findAll(MethodCallExpr.class,
                call -> call.getNameAsString().equals(consume.getNameAsString()));
        int keysIndex = consume.getParameters().indexOf(selected);
        int propertyIndex = consume.getParameters().indexOf(records);
        if (calls.size() != 1 || keysIndex < 0 || propertyIndex < 0) {
            return Optional.empty();
        }
        MethodCallExpr call = calls.getFirst();
        if (call.getArguments().size() != consume.getParameters().size() || !sameOwner(call, owner)) {
            return Optional.empty();
        }
        VariableDeclarator keys = LocalTypes.stableLocal(call.getArgument(keysIndex)).orElse(null);
        if (keys == null || !(keys.getInitializer().orElse(null) instanceof ObjectCreationExpr init)
                || !init.getArguments().isEmpty() || init.getAnonymousClassBody().isPresent()
                || EMPTY_MAPS.stream().noneMatch(name -> LibraryTypes.isType(init.getType(), name))) {
            return Optional.empty();
        }
        Statement point = entry(call, keys);
        if (point == null || !(point.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return Optional.empty();
        }
        int position = block.getStatements().indexOf(point);
        if (position < 2 || !Nodes.isInside(keys, block.getStatement(position - 2))
                || !block.getStatement(position - 1).isExpressionStmt()
                || !(block.getStatement(position - 1).asExpressionStmt().getExpression() instanceof MethodCallExpr first)
                || !sameOwner(first, owner) || !sameArguments(first, call)) {
            return Optional.empty();
        }
        MethodDeclaration populate = MethodCalls.findCallee(first, owner).orElse(null);
        if (populate == null || populate == consume || !populate.isPrivate()
                || populate.getParameters().size() != call.getArguments().size()) {
            return Optional.empty();
        }
        return Optional.of(new MapPassSequence(populate, populate.getParameter(keysIndex), populate.getParameter(propertyIndex)));
    }

    private static Statement entry(MethodCallExpr call, VariableDeclarator keys) {
        if (!(call.getParentNode().orElse(null) instanceof Statement site) || !site.isExpressionStmt()) {
            return null;
        }
        Statement top = site;
        if (site.getParentNode().orElse(null) instanceof BlockStmt body) {
            if (!(body.getParentNode().orElse(null) instanceof IfStmt)) {
                return site;
            }
            if (body.getStatements().size() != 1) {
                return null;
            }
            top = body;
        }
        if (top.getParentNode().orElse(null) instanceof IfStmt check && check.getThenStmt() == top
                && check.getCondition() instanceof UnaryExpr negation
                && negation.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT
                && negation.getExpression() instanceof MethodCallExpr test
                && test.getNameAsString().equals("isEmpty") && test.getArguments().isEmpty()
                && test.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == keys) {
            return check;
        }
        return null;
    }

    private static boolean sameArguments(MethodCallExpr first, MethodCallExpr second) {
        if (first.getArguments().size() != second.getArguments().size()) {
            return false;
        }
        for (int i = 0; i < first.getArguments().size(); i++) {
            Expression original = first.getArgument(i);
            Expression forwarded = second.getArgument(i);
            Node actual = LocalTypes.findDeclaration(original).orElse(null);
            if (!(original instanceof NameExpr) || !(forwarded instanceof NameExpr) || actual == null
                    || LocalTypes.findDeclaration(forwarded).orElse(null) != actual
                    || !(actual instanceof Parameter || LocalTypes.stableLocal(original).isPresent())) {
                return false;
            }
            for (int previous = 0; previous < i; previous++) {
                if (LocalTypes.findDeclaration(first.getArgument(previous)).orElse(null) == actual) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean sameOwner(MethodCallExpr call, ClassOrInterfaceDeclaration owner) {
        return call.getScope().map(Expression::isThisExpr).orElse(true)
                && call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null) == owner;
    }
}
