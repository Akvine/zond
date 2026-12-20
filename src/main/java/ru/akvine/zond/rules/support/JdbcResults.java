package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.DbSchema;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Один анализ вариантов SQL для всех правил чтения результата. Индекс сохраняет только найденные проблемы. */
public final class JdbcResults {
    public enum Kind {
        SCALAR_WIDTH, INDEX, LABEL, NULL_AGGREGATE, BEAN, TYPE, CONVERSION
    }

    public record Problem(Kind kind, Node site, String detail) {}

    public record Index(List<Problem> problems) {}

    private static final Set<String> SCALARS = Set.of("queryForObject", "queryForList");
    private static final Set<String> MAPPERS = Set.of("query", "queryForObject", "queryForStream");
    private final List<Problem> problems = new ArrayList<>();
    private final ProjectClasses classes;
    private final DbSchema schema;

    private JdbcResults(ProjectClasses classes, DbSchema schema) {
        this.classes = classes;
        this.schema = schema;
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        Index index = context.indexes().module(Index.class, () -> {
            List<MethodCallExpr> queries = scan.calls("query", "queryForObject", "queryForList", "queryForStream",
                    "executeQuery").toList();
            if (queries.isEmpty()) {
                return new Index(List.of());
            }
            return new JdbcResults(scan.classes(), DbSchema.of(context)).analyze(queries);
        });
        for (Problem problem : index.problems()) {
            if (problem.kind() == kind) {
                scan.report(problem.site(), problem.detail());
            }
        }
    }

    private Index analyze(List<MethodCallExpr> calls) {
        for (MethodCallExpr call : calls) {
            if (call.getNameAsString().equals("executeQuery")) {
                ResultSetReaders.queryForCursor(call).ifPresent(sql -> inspect(call, sql, DaoApi.PREPARED));
                continue;
            }
            DaoApi api = DaoApi.of(call).orElse(null);
            if ((api == DaoApi.TEMPLATE || api == DaoApi.NAMED_TEMPLATE) && call.getArguments().size() > 1) {
                inspect(call, call.getArgument(0), api);
            }
        }
        return new Index(List.copyOf(problems));
    }

    private void inspect(MethodCallExpr call, Expression sql, DaoApi api) {
        QueryVariants engine = new QueryVariants();
        QueryFragments queries = engine.alternatives(sql);
        if (queries.variants().isEmpty()) {
            return;
        }
        DbSchema visible = schema.visibleFrom(call);
        List<ResultSetReaders.Read> reads = new ArrayList<>();
        List<JdbcBeanMapper> beans = new ArrayList<>();
        ClassExpr scalar = null;
        if (api == DaoApi.PREPARED) {
            reads.addAll(ResultSetReaders.cursor(call));
        } else {
            for (int i = 1; i < call.getArguments().size(); i++) {
                Expression argument = call.getArgument(i);
                Expression value = ResultSetReaders.source(argument).orElse(null);
                if (value instanceof ClassExpr type && SCALARS.contains(call.getNameAsString())) {
                    if (scalar == null && scalarTypeArgument(api, call, i)) {
                        scalar = type;
                    }
                } else if (value != null && MAPPERS.contains(call.getNameAsString())) {
                    JdbcBeanMapper.of(value, argument).ifPresent(beans::add);
                    reads.addAll(ResultSetReaders.mapper(value, classes));
                }
            }
        }
        if (scalar == null && reads.isEmpty() && beans.isEmpty()) {
            return;
        }
        for (QueryFragments.Variant variant : queries.variants()) {
            SqlProjection shape = SqlProjection.select(variant.text(), visible).orElse(null);
            if (shape == null) {
                continue;
            }
            QueryBindingPath path = new QueryBindingPath(engine, variant);
            if (scalar != null && reads.isEmpty() && beans.isEmpty()) {
                scalar(call, scalar, shape);
            }
            for (ResultSetReaders.Read read : reads) {
                if (read.reachable(path)) {
                    inspectRead(read, shape, path);
                }
            }
            for (JdbcBeanMapper bean : beans) {
                bean.check(call, shape, this);
            }
        }
    }

    // У JdbcTemplate после RowMapper могут идти произвольные значения, в том числе литерал Class.
    private boolean scalarTypeArgument(DaoApi api, MethodCallExpr call, int index) {
        if (api == DaoApi.NAMED_TEMPLATE) {
            return index == 2 && call.getArguments().size() == 3;
        }
        if (index == 1) {
            return true;
        }
        if (index != call.getArguments().size() - 1 || index > 3) {
            return false;
        }
        // Прежние перегрузки принимают Object[] args, опциональный int[] argTypes, затем requiredType.
        for (int i = 1; i < index; i++) {
            Expression argument = Nodes.unwrap(call.getArgument(i));
            if (!argument.isArrayCreationExpr() && !argument.isNullLiteralExpr()
                    && LocalTypes.typeOf(argument).filter(type -> type.endsWith("[]")).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private void scalar(MethodCallExpr call, ClassExpr target, SqlProjection shape) {
        if (!shape.fixedWidth() || target.getType().isVoidType()) {
            return;
        }
        if (shape.columns().size() != 1) {
            report(Kind.SCALAR_WIDTH, call, call.getNameAsString() + " с " + target
                    + " ожидает одну колонку. Запрос возвращает " + shape.columns().size()
                    + ". Выберите одну колонку или передайте RowMapper");
            return;
        }
        SqlProjection.Column column = shape.columns().getFirst();
        String targetType = LocalTypes.typeName(target.getType());
        conversion(call, column, targetType);
        if (call.getNameAsString().equals("queryForObject")) {
            checkNullAggregate(call, column, targetType);
        }
    }

    private void checkNullAggregate(MethodCallExpr call, SqlProjection.Column column, String targetType) {
        String aggregate = column.nullableAggregate();
        if (!aggregate.isEmpty() && JdbcNullUse.requiresValue(call, targetType)) {
            report(Kind.NULL_AGGREGATE, call, aggregate
                    + " на пустой выборке возвращает NULL. Разыменование результата или распаковка в примитив"
                    + " вызовет NullPointerException. Обработайте null или используйте COALESCE");
        }
    }

    private void inspectRead(ResultSetReaders.Read reader, SqlProjection shape, QueryBindingPath path) {
        MethodCallExpr read = reader.getter();
        Expression key = reader.key();
        Optional<Long> number = path.position(key);
        if (number.isPresent()) {
            long index = number.get();
            if (index < 1 || shape.fixedWidth() && index > shape.columns().size()) {
                report(Kind.INDEX, reader.keySite(), read.getNameAsString() + " использует индекс " + index
                        + ". Нумерация JDBC начинается с 1"
                        + (shape.fixedWidth() ? ", число колонок в SELECT равно " + shape.columns().size() : ""));
            } else if (shape.fixedWidth()) {
                checkColumn(read, shape.columns().get((int) index - 1));
            }
            return;
        }
        Optional<String> label = path.key(key);
        if (label.isEmpty()) {
            return;
        }
        SqlProjection.Column column = shape.find(label.get()).orElse(null);
        if (column != null) {
            checkColumn(read, column);
        } else if (shape.completeLabels()) {
            report(Kind.LABEL, reader.keySite(), "Метка '" + label.get() + "' отсутствует в результате SELECT "
                    + shape.labels() + ". Для колонки с AS используйте её псевдоним");
        }
    }

    private void checkColumn(MethodCallExpr read, SqlProjection.Column column) {
        String targetType = SqlConversions.getterType(read);
        conversion(read, column, targetType);
        checkNullAggregate(read, column, targetType);
    }

    public void conversion(Node site, SqlProjection.Column column, String javaType) {
        SqlConversions.risk(column.type(), javaType).ifPresent(risk -> {
            Kind kind = risk == SqlConversions.Risk.INCOMPATIBLE ? Kind.TYPE : Kind.CONVERSION;
            report(kind, site, "Колонка '" + column.label() + "', "
                    + SqlConversions.detail(risk, column.type(), javaType));
        });
    }

    public void report(Kind kind, Node node, String detail) {
        problems.add(new Problem(kind, node, detail));
    }
}
