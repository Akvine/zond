package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstructorFields;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapAccess;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PersistenceAccessors;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.List;
import java.util.Set;

/** Когда ключ сортировки совпадает с ключом TreeMap, можно читать саму карту в нужном направлении. */
public record RankedMap(boolean descending) {
    private static final Set<String> READS = Set.of("size", "get", "getOrDefault", "isEmpty", "containsKey", "values",
            "containsValue", "hashCode", "toString", "equals");

    public static RankedMap find(MethodCallExpr sorted, List<SourceFile> sources) {
        if (sorted.getArguments().size() != 1 || sorted.getScope().isEmpty()) {
            return null;
        }
        Expression input = LocalTypes.initialExpression(sorted.getScope().orElseThrow());
        if (!(input instanceof MethodCallExpr stream) || !stream.getNameAsString().equals("stream")
                || !stream.getArguments().isEmpty() || stream.getScope().isEmpty()
                || !(LocalTypes.initialExpression(stream.getScope().orElseThrow()) instanceof MethodCallExpr values)
                || !values.getNameAsString().equals("values") || values.getScope().isEmpty()) {
            return null;
        }
        Expression comparator = LocalTypes.initialExpression(sorted.getArgument(0));
        boolean descending = comparator instanceof MethodCallExpr reverse && reverse.getNameAsString().equals("reversed")
                && reverse.getArguments().isEmpty() && reverse.getScope().isPresent();
        if (descending) {
            comparator = LocalTypes.initialExpression(comparator.asMethodCallExpr().getScope().orElseThrow());
        }
        if (!(comparator instanceof MethodCallExpr comparison) || !comparison.getNameAsString().equals("comparing")
                || !LibrarySymbols.on(comparison, "java.util.Comparator") || comparison.getArguments().size() != 1
                || !(comparison.getArgument(0) instanceof MethodReferenceExpr key)) {
            return null;
        }
        VariableDeclarator data = map(values.getScope().orElseThrow(), sources);
        return data != null && aligned(data, key, sources) ? new RankedMap(descending) : null;
    }

    public static VariableDeclarator map(Expression source, List<SourceFile> sources) {
        Expression reference = LocalTypes.aliasReference(source);
        Expression initial = LocalTypes.initialExpression(reference);
        if (initial instanceof MethodCallExpr factory) {
            List<MethodDeclaration> targets = CallGraph.of(sources).targetsOf(factory);
            if (targets.size() != 1 || targets.getFirst().getBody().isEmpty()) {
                return null;
            }
            MethodDeclaration method = targets.getFirst();
            List<ReturnStmt> returns = method.getBody().orElseThrow().findAll(ReturnStmt.class,
                    statement -> !Nodes.isInNestedScope(statement, method));
            if (returns.size() != 1 || returns.getFirst().getExpression().isEmpty()) {
                return null;
            }
            reference = LocalTypes.aliasReference(returns.getFirst().getExpression().orElseThrow());
            initial = LocalTypes.initialExpression(reference);
        }
        if (!(initial instanceof ObjectCreationExpr tree) || !tree.getArguments().isEmpty()
                || tree.getAnonymousClassBody().isPresent() || !LibraryTypes.compatible(tree.getType(), "java.util.TreeMap")) {
            return null;
        }
        return LocalTypes.stableLocal(reference).orElse(null);
    }

    public static boolean aligned(VariableDeclarator map, MethodReferenceExpr key, List<SourceFile> sources) {
        Node scope = Nodes.localBindingScope(map).orElse(null);
        if (scope == null) {
            return false;
        }
        boolean found = false;
        ConstructorFields constructors = new ConstructorFields(new PersistenceAccessors());
        for (NameExpr use : scope.findAll(NameExpr.class, name -> name.getNameAsString().equals(map.getNameAsString()))) {
            if (LocalTypes.findDeclaration(use).orElse(null) != map || use.getParentNode().orElse(null) instanceof ReturnStmt) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call) || call.getScope().orElse(null) != use) {
                return false;
            }
            if (READS.contains(call.getNameAsString())) {
                continue;
            }
            if (!call.getNameAsString().equals("put") || call.getArguments().size() != 2
                    || !(call.getArgument(1) instanceof ObjectCreationExpr row)
                    || !(ProjectClasses.of(sources).resolveType(row.getType()).orElse(null) instanceof RecordDeclaration record)
                    || !record.getMethodsByName(key.getIdentifier()).isEmpty()) {
                return false;
            }
            Integer position = constructors.of(row, record).get(key.getIdentifier());
            if (position == null || position < 0 || position >= row.getArguments().size()
                    || !new MapAccess(call).same(call.getArgument(0), row.getArgument(position))) {
                return false;
            }
            found = true;
        }
        return found;
    }

    public String advice(long required) {
        String view = descending ? "descendingMap().values()" : "values()";
        return "TreeMap уже упорядочена по тому же ключу, но sorted() буферизует весь набор ради первых K = "
                + required + " записей. Если этот порядок гарантирован, используйте NavigableMap и " + view
                + " с теми же skip и limit. Повторная сортировка не потребуется.";
    }
}
