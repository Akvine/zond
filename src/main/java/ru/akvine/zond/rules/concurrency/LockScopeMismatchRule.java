package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class LockScopeMismatchRule extends EnterpriseRule {
    private static final Pattern MUTATION = Pattern.compile(".*(INCREMENT|DECREMENT)");

    public LockScopeMismatchRule() {
        super(RuleCodes.LOCK_SCOPE_MISMATCH_RULE_CODE,
                "Разные мониторы защищают изменения одного поля",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        for (SourceFile file : scan.context().sources()) {
            Map<Node, SynchronizedStmt> monitors = new IdentityHashMap<>();
            for (SynchronizedStmt block : file.nodesOf(SynchronizedStmt.class)) {
                List<Expression> writes = new ArrayList<>();
                block.findAll(AssignExpr.class).forEach(a -> writes.add(a.getTarget()));
                block.findAll(UnaryExpr.class).stream().filter(u -> MUTATION.matcher(u.getOperator().name()).matches())
                        .forEach(u -> writes.add(u.getExpression()));
                for (Expression write : writes) {
                    if (write.findAncestor(SynchronizedStmt.class).orElse(null) != block) {
                        continue;
                    }
                    Node declaration = LocalTypes.findDeclaration(write).orElse(null);
                    if (!(declaration instanceof VariableDeclarator v)
                            || !(v.getParentNode().orElse(null) instanceof FieldDeclaration)) {
                        continue;
                    }
                    SynchronizedStmt first = monitors.putIfAbsent(v, block);
                    if (first != null && !ref(first.getExpression()).equals(ref(block.getExpression()))
                            && first.findAncestor(SynchronizedStmt.class).isEmpty() && block.findAncestor(SynchronizedStmt.class).isEmpty()) {
                        scan.report(write, v.getNameAsString() + " меняют под " + first.getExpression() + " и " + block.getExpression());
                    }
                }
            }
        }
    }
}
