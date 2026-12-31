package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;

/** Если обход начинается с известного значения, выход сразу после запроса может исключать повтор. */
public final class IterationExit {
    private IterationExit() {
    }

    public static IterationUse after(Node site, ForEachStmt loop) {
        IterationNumbers numbers = IterationNumbers.of(loop);
        if (numbers != null && numbers.atMostOnce(loop, site)) {
            return IterationUse.ONCE;
        }
        if (!(loop.getBody() instanceof BlockStmt block) || block.getStatements().size() < 2
                || !block.getStatement(0).isExpressionStmt() || !Nodes.isInside(site, block.getStatement(0))
                || !(block.getStatement(1) instanceof IfStmt branch)) {
            return IterationUse.REPEATED;
        }
        VariableDeclarator element = loop.getVariableDeclarator();
        Expression test = branch.getCondition();
        if (test.findFirst(NameExpr.class, name -> name.getNameAsString().equals(element.getNameAsString())
                && LocalTypes.findDeclaration(name).orElse(null) == element).isEmpty()
                || ConstantValues.isReassigned(element)) {
            return IterationUse.REPEATED;
        }
        boolean stop = Loops.alwaysExits(branch.getThenStmt(), 0);
        boolean otherwise = branch.getElseStmt().filter(other -> Loops.alwaysExits(other, 0)).isPresent();
        if (stop == otherwise) {
            return IterationUse.REPEATED;
        }
        if (numbers != null) {
            ArgumentFacts facts = new ArgumentFacts();
            facts.assumeValue(element, numbers.first());
            Boolean matches = facts.condition(test).orElse(null);
            if (matches != null) {
                return matches == stop ? IterationUse.ONCE : IterationUse.REPEATED;
            }
        }
        return IterationUse.EXIT_DEPENDENT;
    }
}
