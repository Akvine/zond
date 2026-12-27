package ru.akvine.zond.rules.support.sql;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.JdbcBatchValues;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.JdbcNamedRow;
import ru.akvine.zond.rules.support.JdbcPositionCounter;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.NumericTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.StatementBindings;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Дубликаты внутри одного пакета. Не выводим ключ из названия поля и не предполагаем уникальность внешнего ключа. */
public final class DuplicateInsertKeys {
    private static final Set<String> EXECUTE = Set.of("executeBatch", "executeLargeBatch");
    private static final Set<String> PRIMITIVE = Set.of("setBoolean", "setByte", "setInt", "setLong", "setShort");
    private static final int MAX_ROWS = 1024;

    private DuplicateInsertKeys() {
    }

    public static void inspect(Review scan) {
        DbSchema schema = DbSchema.of(scan.context());
        if (schema.isEmpty()) {
            return;
        }
        scan.calls("prepareStatement", "batchUpdate").forEach(call -> {
            if (call.getArguments().isEmpty() || call.getScope().isEmpty()
                    || call.findCompilationUnit().filter(unit -> ConstantValues.isUnreachable(call, unit)).isPresent()) {
                return;
            }
            if (call.getNameAsString().equals("prepareStatement")) {
                if (DaoApi.of(call).orElse(null) == DaoApi.PREPARED) {
                    JdbcInsertKeys.read(schema, call, false).ifPresent(insert -> raw(scan, call, insert));
                }
            } else if (call.getArguments().size() >= 2 && call.getArguments().size() <= 3
                    && JdbcBatches.hasSpringContract(call.getScope().get())) {
                boolean named = JdbcBatches.isNamedTemplate(call.getScope().get());
                JdbcInsertKeys.read(schema, call, named).ifPresent(insert -> spring(scan, call, insert, named));
            }
        });
    }

    private static void spring(Review scan, MethodCallExpr call, JdbcInsertKeys insert, boolean named) {
        List<Expression> rows = JdbcBatchValues.rows(call).orElse(List.of());
        if (rows.size() < 2) {
            return;
        }
        Batch batch = new Batch(insert);
        for (int i = 0; i < Math.min(rows.size(), MAX_ROWS); i++) {
            Expression row = rows.get(i);
            Map<String, Object> values = new HashMap<>();
            if (named) {
                JdbcNamedRow data = new JdbcNamedRow(row, call);
                if (!data.complete()) {
                    continue;
                }
                for (String name : insert.parameters()) {
                    Expression value = data.value(name);
                    if (value != null) {
                        values.put(name, constant(value));
                    }
                }
            } else {
                List<Expression> cells = JdbcBatchValues.unchangedElements(row, call).orElse(List.of());
                if (cells.size() != insert.parameters().size()) {
                    continue;
                }
                for (int j = 0; j < cells.size(); j++) {
                    values.put(insert.parameters().get(j), constant(cells.get(j)));
                }
            }
            if (batch.repeated(values)) {
                report(scan, row);
                return;
            }
        }
    }

    private static Object constant(Expression expression) {
        Object value = ConstantValues.evaluate(expression).orElse(null);
        return value instanceof String || value instanceof Long || value instanceof Boolean ? value : null;
    }

    private static void raw(Review scan, MethodCallExpr creation, JdbcInsertKeys insert) {
        if (!(creation.getParentNode().orElse(null) instanceof VariableDeclarator variable)
                || ConstantValues.isReassigned(variable)) {
            return;
        }
        Node scope = variable.getParentNode().flatMap(Node::getParentNode).orElse(null);
        BlockStmt body = scope instanceof TryStmt resource ? resource.getTryBlock()
                : variable.findAncestor(BlockStmt.class).orElse(null);
        if (body == null) {
            return;
        }
        Batch batch = new Batch(insert);
        Map<String, Object> values = new HashMap<>();
        JdbcPositionCounter positions = new JdbcPositionCounter();
        Node duplicate = null;
        for (NameExpr use : body.findAll(NameExpr.class)) {
            if (LocalTypes.aliasRoot(use).orElse(null) != variable) {
                continue;
            }
            if (use.getParentNode().orElse(null) instanceof VariableDeclarator alias
                    && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use || !directCall(body, call)) {
                return;
            }
            String name = call.getNameAsString();
            if (StatementBindings.jdbcParameter(name) && call.getArguments().size() >= 2) {
                Expression key = call.getArgument(0);
                Integer number = NumericTypes.intConstant(key)
                        .or(() -> positions.position(key).map(Long::intValue)).orElse(null);
                if (number == null || number < 1 || number > insert.parameters().size()) {
                    return;
                }
                Object value = constant(call.getArgument(1));
                // Недоступное значение различно для каждого сеттера. Без повторного set сохраняется та же ссылка.
                if (name.equals("setNull") || call.getArgument(1).isNullLiteralExpr()) {
                    value = null;
                } else if (value == null && PRIMITIVE.contains(name)) {
                    value = new Object();
                }
                values.put(number.toString(), value);
            } else if (name.equals("clearParameters")) {
                values.clear();
            } else if (name.equals("addBatch") && call.getArguments().isEmpty()) {
                if (values.size() != insert.parameters().size()) {
                    return;
                }
                if (batch.repeated(values) && duplicate == null) {
                    duplicate = call;
                }
            } else if (EXECUTE.contains(name) || name.equals("clearBatch")) {
                if (EXECUTE.contains(name) && duplicate != null) {
                    report(scan, duplicate);
                    return;
                }
                batch = new Batch(insert);
                duplicate = null;
            } else {
                return;
            }
        }
    }

    private static boolean directCall(BlockStmt body, MethodCallExpr call) {
        Node parent = call.getParentNode().orElse(null);
        if (EXECUTE.contains(call.getNameAsString())) {
            // Присваивание результата, return и аргумент вызова не откладывают выполнение пакета.
            while (parent instanceof VariableDeclarator || parent instanceof VariableDeclarationExpr
                    || parent instanceof EnclosedExpr || parent instanceof MethodCallExpr || parent instanceof AssignExpr) {
                parent = parent.getParentNode().orElse(null);
            }
            if (parent instanceof ReturnStmt) {
                return parent.getParentNode().orElse(null) == body;
            }
        }
        return parent instanceof ExpressionStmt statement && statement.getParentNode().orElse(null) == body;
    }

    private static void report(Review scan, Node site) {
        scan.reportAt(site, "Две строки одного INSERT-пакета повторяют ключ, объявленный уникальным в миграциях. "
                + "Проверьте значения и повторную установку параметров перед addBatch().");
    }

    public static final class Batch {
        private final Map<List<String>, Set<List<Object>>> seen = new HashMap<>();

        public Batch(JdbcInsertKeys insert) {
            for (List<String> key : insert.keys()) {
                seen.put(key, new HashSet<>());
            }
        }

        public boolean repeated(Map<String, Object> values) {
            for (Map.Entry<List<String>, Set<List<Object>>> entry : seen.entrySet()) {
                if (entry.getValue().size() >= MAX_ROWS) {
                    continue;
                }
                List<Object> key = entry.getKey().stream().map(values::get).toList();
                if (key.stream().noneMatch(Objects::isNull) && !entry.getValue().add(key)) {
                    return true;
                }
            }
            return false;
        }
    }
}
