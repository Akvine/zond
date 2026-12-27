package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.hibernate.QuerySession;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Режим исполнения определяет внешняя команда, даже если CTE или подзапрос меняет данные. */
@Component
public class QueryExecutionModeRule extends AbstractRule {
    private static final Set<String> JDBC = Set.of("executeQuery", "executeUpdate", "executeLargeUpdate");
    private static final Set<String> UPDATE_COUNT = Set.of("executeUpdate", "executeLargeUpdate", "update");
    private static final Set<String> MODIFICATIONS = Set.of("insert", "update", "delete", "merge");

    @Override
    public String code() {
        return RuleCodes.QUERY_EXECUTION_MODE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет SELECT, запущенный как изменение данных, и запросы без результата, запущенные как выборка "
                + "через JDBC, Spring JDBC и JPA/Hibernate";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if (call.getScope().isEmpty() || !JDBC.contains(name) && !DaoApi.templateMethod(name)
                    && !DaoApi.jpaExecution(name)) {
                continue;
            }
            query(call).stream().flatMap(value -> QueryVariants.resolve(value).stream())
                    .flatMap(sql -> mismatch(SqlTokens.parse(sql), name).stream()).distinct()
                    .forEach(message -> violations.add(violation(sourceFile, call.getName(), message)));
        }
        return violations;
    }

    public Optional<Expression> query(MethodCallExpr terminal) {
        String name = terminal.getNameAsString();
        Expression receiver = terminal.getScope().orElseThrow();
        if (!terminal.getArguments().isEmpty()) {
            if (DaoApi.templateMethod(name) && DaoApi.of(terminal).isPresent()
                    || JDBC.contains(name) && statement(receiver)) {
                return Optional.of(terminal.getArgument(0));
            }
            return Optional.empty();
        }
        return QuerySession.factory(terminal).filter(call -> {
            DaoApi api = DaoApi.of(call).orElse(null);
            return JDBC.contains(name) && api == DaoApi.PREPARED || DaoApi.jpaExecution(name) && api == DaoApi.JPA;
        }).map(call -> call.getArgument(0));
    }

    public boolean statement(Expression receiver) {
        if (receiver instanceof MethodCallExpr factory && "createStatement".equals(factory.getNameAsString())) {
            return factory.getScope().filter(JdbcReceivers::connection).isPresent();
        }
        return LocalTypes.typeOf(receiver).filter("Statement"::equals).isPresent()
                && JdbcReceivers.contract(receiver, "Statement", "java.sql.Statement");
    }

    public Optional<String> mismatch(SqlTokens sql, String method) {
        int command = sql.command();
        if (!sql.singleStatement() || command < 0 || !sql.has(command + 1)) {
            return Optional.empty();
        }
        String verb = sql.symbol(command);
        if (UPDATE_COUNT.contains(method)) {
            // SELECT ... INTO создаёт таблицу или присваивает значение. FOR UPDATE по-прежнему возвращает строки.
            if (("select".equals(verb) || "from".equals(verb)) && sql.find(command + 1, 0, "into") < 0) {
                return Optional.of("Метод " + method + "() ожидает число изменённых строк, а запрос возвращает "
                        + "выборку. Используйте метод чтения результата");
            }
        } else if (MODIFICATIONS.contains(verb) && sql.find(command + 1, 0, "returning") < 0
                && sql.find(command + 1, 0, "output") < 0) {
            return Optional.of("Метод " + method + "() ожидает строки результата, а команда " + verb
                    + " без RETURNING или OUTPUT их не возвращает. Используйте метод изменения данных");
        }
        return Optional.empty();
    }
}
