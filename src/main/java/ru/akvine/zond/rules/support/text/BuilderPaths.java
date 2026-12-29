package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import ru.akvine.zond.rules.support.BranchConditions.Path;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogConditions;
import ru.akvine.zond.rules.support.MessageArguments;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Для каждого допустимого пути сначала применяет операции по порядку, затем объединяет видимые части. */
public final class BuilderPaths {
    private static final int MAX_FLAGS = 5;
    private static final int MAX_WORK = 1024;
    private final Map<Expression, Choice> choices = new IdentityHashMap<>();
    private final LogConditions conditions = new LogConditions(MessageArguments.LOCAL);
    private final CallFrame frame;
    private int mask;

    public record Choice(ConditionalExpr value, List<Path> yes) {
        public Expression select(int state) {
            return LogConditions.matches(yes, state) ? value.getThenExpr() : value.getElseExpr();
        }
    }

    public record Write(MethodCallExpr method, List<Path> paths) {
    }

    public BuilderPaths(Expression site) {
        this.frame = new CallFrame(site);
    }

    public static boolean needed(ObjectCreationExpr creation, List<MethodCallExpr> history, Expression site) {
        if (hasChoice(creation.getArguments())) {
            return true;
        }
        for (MethodCallExpr call : history) {
            if (Branches.isConditionalBefore(call, site) || hasChoice(call.getArguments())) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasChoice(List<Expression> arguments) {
        for (Expression argument : arguments) {
            if (LocalTypes.initialExpression(argument) instanceof ConditionalExpr) {
                return true;
            }
        }
        return false;
    }

    public void addChoices(List<Expression> arguments) {
        for (Expression argument : arguments) {
            if (LocalTypes.initialExpression(argument) instanceof ConditionalExpr choice) {
                List<Path> yes = conditions.when(choice.getCondition(), true, frame, 0);
                mask |= LogConditions.bits(yes);
                choices.put(argument, new Choice(choice, yes));
            }
        }
    }

    /** Switch, исключительные переходы и повторения остаются в консервативной модели. */
    public static boolean ifBranches(MethodCallExpr event, Expression site, Node owner) {
        for (Node node = event; node != owner && node != null; node = node.getParentNode().orElse(null)) {
            if (Nodes.isInside(site, node)) {
                break;
            }
            if (!(node instanceof Expression || node instanceof ExpressionStmt || node instanceof BlockStmt
                    || node instanceof IfStmt) || node instanceof ConditionalExpr || node instanceof BinaryExpr) {
                return false;
            }
        }
        return true;
    }

    public TextSnapshot evaluate(ObjectCreationExpr creation, List<MethodCallExpr> history, Expression site,
                                 MethodCallExpr slice) {
        Node owner = Nodes.enclosingCallable(site).orElse(null);
        List<Path> terminal = conditions.at(site, owner, frame);
        mask = LogConditions.bits(terminal);
        addChoices(creation.getArguments());
        List<Write> writes = new ArrayList<>();
        for (MethodCallExpr event : history) {
            boolean optional = Branches.isConditionalBefore(event, site);
            if (optional && !ifBranches(event, site, owner)) {
                return null;
            }
            List<Path> paths = optional ? conditions.at(event, owner, frame) : LogConditions.ALWAYS;
            mask |= LogConditions.bits(paths);
            addChoices(event.getArguments());
            writes.add(new Write(event, paths));
        }
        int flags = Integer.bitCount(mask);
        if (conditions.incomplete() || flags > MAX_FLAGS || history.size() * (1 << flags) > MAX_WORK) {
            return null;
        }
        List<Expression> result = new ArrayList<>();
        Set<Expression> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean uncertain = false;
        int variants = 0;
        for (int state = mask; ; state = (state - 1) & mask) {
            if (LogConditions.matches(terminal, state)) {
                List<MethodCallExpr> sequence = new ArrayList<>();
                for (Write write : writes) {
                    if (LogConditions.matches(write.paths(), state)) {
                        sequence.add(write.method());
                    }
                }
                TextSnapshot value = TextSnapshot.read(creation, sequence, site, slice, true);
                if (value == null) {
                    return null;
                }
                variants++;
                uncertain |= value.conditional();
                for (Expression part : value.inputs()) {
                    Choice choice = choices.get(part);
                    Expression selected = choice == null ? part : choice.select(state);
                    if (seen.add(selected)) {
                        result.add(selected);
                    }
                }
            }
            if (state == 0) {
                break;
            }
        }
        return new TextSnapshot(result, uncertain || variants > 1);
    }
}
