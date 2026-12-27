package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.QueryBindingPath;
import ru.akvine.zond.rules.support.ResultSetReaders;
import ru.akvine.zond.rules.support.StatementBindings;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Состояние одного CallableStatement. IN сохраняется между выполнениями, OUT надо зарегистрировать до первого. */
public final class RoutineBindings {
    private static final Set<String> EXECUTIONS = Set.of("execute", "executeQuery", "executeUpdate", "executeLargeUpdate");
    private final RoutineDeclarations.Call signature;
    private final QueryBindingPath path;
    private final MethodCallExpr creation;
    private final List<CallableStatements.Problem> problems;
    private final Set<Integer> supplied = new HashSet<>();
    private final Set<Integer> registered = new HashSet<>();
    private final Set<Integer> inOutResults = new HashSet<>();
    private boolean executed;
    private boolean unknown;

    public RoutineBindings(RoutineDeclarations.Call signature, QueryBindingPath path, MethodCallExpr creation,
                           List<CallableStatements.Problem> problems) {
        this.signature = signature;
        this.path = path;
        this.creation = creation;
        this.problems = problems;
    }

    public void escape() {
        unknown = true;
    }

    public boolean reachable(Node site) {
        return path.test(site);
    }

    public void apply(MethodCallExpr event, boolean conditional) {
        String name = event.getNameAsString();
        if (event.getArguments().isEmpty()) {
            if (name.equals("clearParameters")) {
                if (!conditional) {
                    supplied.clear();
                    inOutResults.clear();
                }
            } else if (EXECUTIONS.contains(name)) {
                execute(event);
            }
            return;
        }
        boolean register = name.equals("registerOutParameter") && event.getArguments().size() >= 2;
        boolean input = StatementBindings.jdbcParameter(name) && event.getArguments().size() >= 2;
        boolean read = ResultSetReaders.getter(event) && !name.equals("findColumn");
        if (!register && !input && !read) {
            return;
        }
        Long position = path.position(event.getArgument(0)).orElse(null);
        if (position == null) {
            // Именованные параметры, индексы из циклов и привязка вне проекта неизвестны.
            if (register || input) {
                escape();
            }
            return;
        }
        if (position < 1 || position > signature.positions().size()) {
            problem(CallableStatements.Kind.INDEX, event, "Позиция " + position
                    + " вне диапазона CallableStatement. Маркеров ? в вызове " + signature.positions().size()
                    + ", нумерация с единицы и включает возвращаемое значение функции.");
            return;
        }
        int index = position.intValue();
        RoutineDeclarations.Mode mode = signature.at(index);
        if (read) {
            read(event, index);
        } else if (register) {
            if (mode == RoutineDeclarations.Mode.IN) {
                problem(CallableStatements.Kind.DIRECTION, event, signature.name() + " принимает параметр "
                        + index + " только как IN. Проверьте номер в registerOutParameter().");
            } else {
                registered.add(index);
            }
        } else {
            supplied.add(index);
            inOutResults.remove(index);
        }
    }

    private void read(MethodCallExpr event, int index) {
        if (unknown) {
            return;
        }
        if (!executed) {
            problem(CallableStatements.Kind.EARLY_READ, event, "Чтение параметра " + index
                    + " предшествует выполнению этого CallableStatement.");
        } else if (!registered.contains(index)) {
            problem(CallableStatements.Kind.MISSING, event, "Для параметра " + index
                    + " нет registerOutParameter() до выполнения процедуры.");
        }
    }

    private void execute(MethodCallExpr event) {
        if (unknown) {
            return;
        }
        for (int index = 1; index <= signature.positions().size(); index++) {
            RoutineDeclarations.Mode mode = signature.at(index);
            boolean input = supplied.contains(index);
            boolean output = registered.contains(index);
            if (!input && (mode == RoutineDeclarations.Mode.IN || mode == RoutineDeclarations.Mode.INOUT)) {
                problem(CallableStatements.Kind.MISSING, event, "Не задано входное значение параметра "
                        + index + " (" + mode + ").");
                return;
            }
            if (!output && (mode == RoutineDeclarations.Mode.OUT || mode == RoutineDeclarations.Mode.INOUT)) {
                problem(CallableStatements.Kind.MISSING, event, "Параметр " + index + " (" + mode
                        + ") нужно зарегистрировать через registerOutParameter() до выполнения.");
                return;
            }
            if (!input && !output) {
                problem(CallableStatements.Kind.MISSING, event, "Маркер ? с номером " + index
                        + " не связан со значением или выходным параметром JDBC.");
                return;
            }
            if (input && output && mode == RoutineDeclarations.Mode.INOUT) {
                if (!inOutResults.add(index)) {
                    problem(CallableStatements.Kind.REUSE, event, "Параметр INOUT " + index
                            + " используется повторно без явного задания входа. Одни драйверы передают прежнее "
                            + "значение, другие — результат предыдущего вызова. Передайте нужное значение явно.");
                    return;
                }
            }
        }
        executed = true;
    }

    private void problem(CallableStatements.Kind kind, MethodCallExpr site, String detail) {
        problems.add(new CallableStatements.Problem(kind, creation, site, detail));
        // Следующие ошибки привязки могут оказаться следствием первого сбоя.
        unknown = true;
    }
}
