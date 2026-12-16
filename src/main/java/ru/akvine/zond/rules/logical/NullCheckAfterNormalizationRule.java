package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

@Component
public class NullCheckAfterNormalizationRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.NULL_CHECK_AFTER_NORMALIZATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет проверку на null после обработки строки, полученной из карты";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private static final Set<String> OPERATIONS = Set.of(
            "trim", "strip", "stripLeading", "stripTrailing", "toUpperCase", "toLowerCase");
    private static final Set<String> MAPS = Set.of(
            "Map", "HashMap", "LinkedHashMap", "SortedMap", "TreeMap", "NavigableMap", "EnumMap",
            "WeakHashMap", "IdentityHashMap", "ConcurrentMap", "ConcurrentHashMap", "ConcurrentSkipListMap");

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (IfStmt branch : sourceFile.nodesOf(IfStmt.class)) {
            NameExpr checked = checkedName(branch);
            if (checked == null || !(LocalTypes.findDeclaration(checked).orElse(null) instanceof VariableDeclarator local)
                    || !immediatelyBefore(local, branch)) {
                continue;
            }
            Expression initial = local.getInitializer().map(Nodes::unwrap).orElse(null);
            if (initial instanceof MethodCallExpr operation && OPERATIONS.contains(operation.getNameAsString())
                    && operation.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr lookup
                    && stringLookup(lookup)) {
                violations.add(violation(sourceFile, operation, "Строка из Map.get обработана вызовом "
                        + operation.getNameAsString() + " до проверки на null. При отсутствии ключа возможен "
                        + "NullPointerException. Сначала проверьте исходное значение, затем обработайте строку"));
            }
        }
        return violations;
    }

    public NameExpr checkedName(IfStmt branch) {
        if (!(Nodes.unwrap(branch.getCondition()) instanceof BinaryExpr comparison)
                || comparison.getOperator() != BinaryExpr.Operator.EQUALS
                && comparison.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
            return null;
        }
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        if (left.isNullLiteralExpr() && right.isNameExpr()) {
            return right.asNameExpr();
        }
        return right.isNullLiteralExpr() && left.isNameExpr() ? left.asNameExpr() : null;
    }

    public boolean immediatelyBefore(VariableDeclarator local, IfStmt branch) {
        if (!(branch.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        Statement declaration = local.findAncestor(Statement.class).orElse(null);
        Statement previous = null;
        for (Statement current : block.getStatements()) {
            if (current == branch) {
                return previous != null && previous == declaration;
            }
            previous = current;
        }
        return false;
    }

    public boolean stringLookup(MethodCallExpr lookup) {
        if (!lookup.getNameAsString().equals("get") || lookup.getArguments().size() != 1
                || lookup.getScope().isEmpty()) {
            return false;
        }
        Expression receiver = Nodes.unwrap(lookup.getScope().get());
        Type type = LibraryTypes.declared(receiver).orElse(null);
        if (type == null || !MAPS.contains(LocalTypes.typeName(type))) {
            return false;
        }
        String owner = LocalTypes.typeName(type);
        String namespace = owner.startsWith("Concurrent") ? "java.util.concurrent." : "java.util.";
        return LibraryTypes.isType(type, namespace + owner)
                && LibraryTypes.argument(type, 1).filter(value -> LibraryTypes.isType(value, "java.lang.String")).isPresent();
    }
}
