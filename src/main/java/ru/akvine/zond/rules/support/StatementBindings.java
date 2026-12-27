package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.TryStmt;

import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Привязка параметров одного PreparedStatement или Query. Имя переменной недостаточно для различения
 * двух запросов в соседних блоках, поэтому сравниваем сами объявления. Ошибку имени или индекса видно
 * в момент установки значения. Отсутствие значения проверяем только при исполнении запроса.
 */
public final class StatementBindings {
    private static final Set<String> JDBC_EXECUTE = Set.of(
            "executeQuery", "execute", "executeUpdate", "executeLargeUpdate", "addBatch");
    private static final Set<String> JDBC_PARAMETERS = Set.of(
            "setArray", "setAsciiStream", "setBigDecimal", "setBinaryStream", "setBlob", "setBoolean", "setByte",
            "setBytes", "setCharacterStream", "setClob", "setDate", "setDouble", "setFloat", "setInt", "setLong",
            "setNCharacterStream", "setNClob", "setNString", "setNull", "setObject", "setRef", "setRowId",
            "setShort", "setSQLXML", "setString", "setTime", "setTimestamp", "setUnicodeStream", "setURL");

    private final Set<String> expected = new LinkedHashSet<>();
    private final Set<String> supplied = new LinkedHashSet<>();
    private final boolean jdbc;
    private final BiConsumer<Node, String> report;
    private final QueryBindingPath reachable;
    private boolean complete = true;
    private JdbcSetterFlow batchFlow;
    private JdbcPositionCounter counter;

    public StatementBindings(QueryParameters parameters, boolean jdbc, BiConsumer<Node, String> report) {
        this(parameters, jdbc, report, QueryBindingPath.any());
    }

    public StatementBindings(QueryParameters parameters, boolean jdbc, BiConsumer<Node, String> report,
                             QueryBindingPath reachable) {
        this.reachable = reachable;
        this.jdbc = jdbc;
        this.report = report;
        int position = 1;
        for (QueryParameters.Token token : parameters.tokens()) {
            expected.add(token.value().equals("?") ? "?" + position++ : token.value());
        }
    }

    public void check(MethodCallExpr creation) {
        Expression outer = follow(creation, null);
        if (outer instanceof MethodCallExpr method && isExecution(method)) {
            return;
        }
        if (outer.getParentNode().orElse(null) instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr declaration) {
            Node scope = declaration.getParentNode().orElse(null);
            if (scope instanceof ExpressionStmt) {
                scope = scope.getParentNode().orElse(null);
            }
            if (scope instanceof TryStmt || scope instanceof BlockStmt) {
                inspectUses(scope, variable, variable.getNameAsString());
            }
        }
    }

    /** JdbcTemplate выполняет запрос сам после возврата из PreparedStatementSetter. */
    public void checkSetter(LambdaExpr setter) {
        checkSetter(setter, 1);
    }

    /** Второй аргумент ParameterizedPreparedStatementSetter содержит текущую строку пакета. */
    public void checkSetter(LambdaExpr setter, int arity) {
        if (setter.getParameters().size() == arity) {
            inspectUses(setter.getBody(), setter.getParameter(0), setter.getParameter(0).getNameAsString());
            execute(setter);
        }
    }

    /** Сначала проверяем общие ошибки привязки, затем пропуски на конкретных строках пакета. */
    public void checkSetter(JdbcBatchSetter setter, MethodCallExpr batch) {
        batchFlow = new JdbcSetterFlow(setter);
        inspectUses(setter.body(), setter.statement(), setter.statement().getNameAsString());
        if (complete && supplied.containsAll(expected) && batchFlow != null) {
            batchFlow.check(batch, expected, report);
        } else {
            execute(setter.site());
        }
    }

    public void inspectUses(Node scope, Node declaration, String name) {
        Set<Node> bindings = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> names = new HashSet<>();
        bindings.add(declaration);
        names.add(name);
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (!names.contains(use.getNameAsString()) || !bindings.contains(LocalTypes.findDeclaration(use).orElse(null))
                    || !reachable.test(use)) {
                continue;
            }
            if (jdbc && use.getParentNode().orElse(null) instanceof VariableDeclarator alias
                    && alias.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                    && alias.getInitializer().orElse(null) == use && !Nodes.isInNestedScope(alias, scope)
                    && !ConstantValues.isReassigned(alias)) {
                bindings.add(alias);
                names.add(alias.getNameAsString());
                continue;
            }
            // Запрос уходит в произвольный код, захватывается отложенным действием либо заменяется.
            // Какие параметры окажутся у него к моменту выполнения, здесь уже неизвестно.
            if (Nodes.isInNestedScope(use, scope) || !(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use) {
                complete = false;
                return;
            }
            Expression last = follow(use, scope);
            if (!jdbc && last instanceof MethodCallExpr method && !isExecution(method)
                    && !(last.getParentNode().orElse(null) instanceof ExpressionStmt)) {
                // В том числе helper(q.setParameter(...)) и передача результата fluent API через псевдоним.
                complete = false;
                return;
            }
        }
    }

    public Expression follow(Expression start, Node scope) {
        Expression current = start;
        while (current.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == current) {
            current = call;
            if (isExecution(call)) {
                batchFlow = null;
                execute(call);
                break;
            }
            String name = call.getNameAsString();
            if (DaoApi.option(name)) {
                continue;
            }
            if (jdbc && "clearParameters".equals(name)) {
                if (batchFlow != null) {
                    batchFlow.reset(call);
                }
                // Условный сброс мог не выполниться, он не доказывает отсутствие значений.
                if (scope != null && call.getParentNode().orElse(null) instanceof ExpressionStmt statement
                        && statement.getParentNode().orElse(null) == body(scope)) {
                    supplied.clear();
                    complete = true;
                }
            } else if (isSetter(name) && call.getArguments().size() >= 2) {
                bind(call);
            } else {
                // Например, Hibernate setProperties(bean) может передать сразу много значений.
                complete = false;
                break;
            }
        }
        return current;
    }

    public Node body(Node scope) {
        return scope instanceof TryStmt block ? block.getTryBlock() : scope;
    }

    public boolean isExecution(MethodCallExpr call) {
        String name = call.getNameAsString();
        return call.getArguments().isEmpty() && (jdbc ? JDBC_EXECUTE.contains(name) : DaoApi.jpaExecution(name));
    }

    public boolean isSetter(String name) {
        return jdbc ? jdbcParameter(name) : DaoApi.jpaBinding(name);
    }

    public static boolean jdbcParameter(String name) {
        return JDBC_PARAMETERS.contains(name);
    }

    public void bind(MethodCallExpr call) {
        Expression key = call.getArgument(0);
        Long number = reachable.position(key).orElse(null);
        if (jdbc && number == null) {
            if (counter == null) {
                counter = new JdbcPositionCounter();
            }
            number = counter.position(key).orElse(null);
        }
        String parameter = number != null ? "?" + number
                : jdbc ? null : reachable.key(key).map(value -> ":" + value).orElse(null);
        if (parameter == null) {
            complete = false;
        } else if (!expected.contains(parameter) || number != null && number <= 0) {
            String detail = jdbc ? "В запросе " + expected.size() + " позиций, нумерация начинается с 1"
                    : "Проверьте имя и номер параметра в тексте запроса";
            report.accept(key, "Вызов " + call.getNameAsString() + " задаёт отсутствующий параметр "
                    + parameter + ". " + detail);
            // Не дублируем ту же опечатку как пропущенный параметр при следующем выполнении.
            complete = false;
        } else {
            // Включаем и условные установки. Сообщаем только о заведомо отсутствующих значениях.
            supplied.add(parameter);
            if (batchFlow != null) {
                batchFlow.binding(call, parameter);
            }
        }
    }

    public void execute(Node site) {
        if (!complete || supplied.containsAll(expected)) {
            return;
        }
        Set<String> missing = new LinkedHashSet<>(expected);
        missing.removeAll(supplied);
        report.accept(site, "К моменту выполнения запроса не заданы параметры " + String.join(", ", missing)
                + ". Задайте их перед выполнением");
    }
}
