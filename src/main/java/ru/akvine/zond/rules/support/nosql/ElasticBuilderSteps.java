package ru.akvine.zond.rules.support.nosql;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

/** Восстанавливает порядок настроек одного SearchRequest.Builder до build или возврата из функции клиента. */
public final class ElasticBuilderSteps {
    private static final String REQUEST = "co.elastic.clients.elasticsearch.core.SearchRequest";

    private ElasticBuilderSteps() {
    }

    public static List<MethodCallExpr> options(Expression end, LambdaExpr factory) {
        List<MethodCallExpr> last = new ArrayList<>();
        Expression base = unfold(end, last);
        if (factory == null && fresh(base)) {
            return List.copyOf(last);
        }
        if (!(base instanceof NameExpr name)) {
            return List.of();
        }
        List<MethodCallExpr> steps = new ArrayList<>();
        BlockStmt body;
        if (factory != null) {
            if (!factory.getParameter(0).getNameAsString().equals(name.getNameAsString())) {
                return List.of();
            }
            if (!(factory.getBody() instanceof BlockStmt block)) {
                return List.copyOf(last);
            }
            body = block;
        } else {
            VariableDeclarator local = LocalTypes.stableLocal(name).orElse(null);
            if (local == null || local.getInitializer().isEmpty()
                    || !fresh(unfold(local.getInitializer().get(), steps))) {
                return List.of();
            }
            body = local.findAncestor(BlockStmt.class).orElse(null);
        }
        if (body == null || !collectBefore(body, name, steps)) {
            return List.of();
        }
        steps.addAll(last);
        return List.copyOf(steps);
    }

    private static boolean collectBefore(BlockStmt body, NameExpr target, List<MethodCallExpr> steps) {
        Statement terminal = target.findAncestor(Statement.class).orElse(null);
        if (terminal == null || terminal.getParentNode().orElse(null) != body) {
            return false;
        }
        for (Statement statement : body.getStatements()) {
            List<NameExpr> uses = statement.findAll(NameExpr.class,
                    use -> use.getNameAsString().equals(target.getNameAsString()));
            if (statement == terminal) {
                return uses.size() == 1 && uses.getFirst() == target;
            }
            if (uses.isEmpty()) {
                continue;
            }
            // Ветвь, передача объекта наружу и псевдоним оставляют итоговую конфигурацию неизвестной.
            if (uses.size() != 1 || !(statement instanceof ExpressionStmt change)
                    || !change.getExpression().isMethodCallExpr()
                    || unfold(change.getExpression(), steps) != uses.getFirst()) {
                return false;
            }
        }
        return false;
    }

    private static Expression unfold(Expression expression, List<MethodCallExpr> steps) {
        Expression base = Nodes.unwrap(expression);
        List<MethodCallExpr> chain = new ArrayList<>();
        while (base instanceof MethodCallExpr call) {
            if (call.getScope().isEmpty() || call.getNameAsString().equals("withJson")
                    || call.getNameAsString().equals("build")) {
                return null;
            }
            chain.add(call);
            base = Nodes.unwrap(call.getScope().get());
        }
        steps.addAll(chain.reversed());
        return base;
    }

    private static boolean fresh(Expression base) {
        if (!(base instanceof ObjectCreationExpr object) || object.getAnonymousClassBody().isPresent()) {
            return false;
        }
        ClassOrInterfaceType type = object.getType();
        return type.getNameAsString().equals("Builder")
                && (type.getScope().filter(owner -> LibraryTypes.isType(owner, REQUEST)).isPresent()
                || LibraryTypes.isType(type, REQUEST + ".Builder"));
    }
}
