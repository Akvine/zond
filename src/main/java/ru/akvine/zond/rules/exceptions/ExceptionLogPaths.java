package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.IfStmt;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.LogConditions;
import ru.akvine.zond.rules.support.MessageArguments;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.BranchConditions.Path;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Передаёт выбор веток catch в модель события, в том числе при повторной проверке условия после log(). */
public final class ExceptionLogPaths {
    private static final int MAX_FLAGS = 5;
    private static final int MASK = (1 << MAX_FLAGS) - 1;
    private final CallFrame frame;
    private final LogConditions conditions;

    public ExceptionLogPaths(CatchClause handler, CallFrame frame) {
        this.frame = frame;
        boolean fluent = handler.getBody().findFirst(MethodCallExpr.class, call ->
                call.getNameAsString().equals("log") && call.getScope().isPresent()).isPresent();
        conditions = fluent ? new LogConditions(MessageArguments.LOCAL) : null;
    }

    public List<Path> follow(Path path, Node node, boolean positive) {
        if (conditions == null || !(node instanceof Expression test)
                || !(test.getParentNode().orElse(null) instanceof IfStmt branch)
                || test != branch.getCondition() || Nodes.enclosingLoop(test).isPresent()) {
            return List.of(path);
        }
        List<Path> results = new ArrayList<>();
        for (Path choice : conditions.when(test, positive, frame, 0)) {
            Path limited = new Path(choice.positive() & MASK, choice.negative() & MASK);
            Path merged = path.merge(limited);
            if (merged != null && !results.contains(merged)) {
                results.add(merged);
            }
        }
        return results;
    }

    public MessageArguments messages(Path path) {
        if (conditions == null || path.positive() == 0 && path.negative() == 0) {
            return MessageArguments.LOCAL;
        }
        return new MessageArguments(Map.of(), frame.facts()::constant, test -> known(path, test));
    }

    public Optional<Boolean> known(Path path, Expression test) {
        boolean yes = possible(path, test, true);
        boolean no = possible(path, test, false);
        return yes == no ? Optional.empty() : Optional.of(yes);
    }

    public boolean possible(Path path, Expression test, boolean positive) {
        for (Path alternative : conditions.when(test, positive, frame, 0)) {
            if (path.merge(alternative) != null) {
                return true;
            }
        }
        return false;
    }
}
