package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ProxyAnnotations;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Метод вызывает один за другим два метода, и каждый из них внутри выполняет один и тот же запрос с теми же
 * аргументами: {@code findValue(key)} читает имя таблицы по ключу, и следом {@code prepare(key)} читает его еще раз.
 * По одному методу повтор не виден - запросы стоят в разных методах и классах. Повтор внутри одного метода
 * показывает jr:512.
 */
@Component
public class RepeatedQueryAcrossCallsRule extends AbstractRule implements ProjectRule {
    private static final int CALL_DEPTH = 4;

    private static final Pattern READ = Pattern.compile(
            "(find|get|read|query|search|load|fetch|select|count|exists)\\w*");
    // getNextNumber(), findForUpdate(id), getReferenceById(id): ответ меняется либо запроса нет вовсе
    private static final Pattern CHANGING = Pattern.compile(
            "(?i)next|increment|generate|lock|forUpdate|random|reference");
    private static final String JDBC_QUERY_PREFIX = "query";
    private static final Set<String> JDBC_WRITES = Set.of("update", "batchUpdate", "execute");
    private static final Set<String> PLAIN_WRITES = Set.of(
            "persist", "merge", "remove", "executeUpdate", "executeBatch", "flush");
    // В транзакции повторный поиск по ключу Hibernate отдаст из контекста без запроса
    private static final Set<String> BY_KEY = Set.of("findById", "getById");
    private static final String CACHEABLE = "Cacheable";

    // Обозначения аргумента запроса: параметр метода по номеру, переменная по имени, постоянное значение по тексту
    private static final String PARAMETER = "#";
    private static final String FIXED = "=";
    private static final Pattern GETTER = Pattern.compile("(get|is)[A-Z]\\w*");

    /**
     * @param id    по чему запросы считаются одним и тем же
     * @param title как назвать запрос в сообщении
     * @param name  имя метода запроса
     */
    public record Query(String id, String title, String name, boolean identityLookup) {
        public Query separateContext() {
            return new Query(id, title, name, false);
        }
    }

    /**
     * Запрос вместе с тем, откуда берутся все его аргументы
     */
    public record Use(Query query, List<String> arguments, ReadConditions conditions) {
        public Use alternative(Use other) {
            Query lookup = other.query().identityLookup() ? query : query.separateContext();
            return new Use(lookup, arguments, conditions.alternative(other.conditions()));
        }

        public String key() {
            return query.id() + "(" + String.join(", ", arguments) + ")";
        }

        public List<String> variables() {
            return arguments.stream().filter(argument -> !argument.startsWith(FIXED)).toList();
        }
    }

    /**
     * Что вызов читает из базы
     *
     * @param uses     запросы по ключу "запрос + аргументы"
     * @param indirect true, если запросы выполняет вызванный метод проекта, а не сам вызов
     */
    public record Reads(MethodCallExpr site, Map<String, Use> uses, boolean indirect) {
    }

    // Что методы читают по своим параметрам и пишут ли они в базу: считается один раз на метод
    public final class Summaries {
        private final CallGraph graph;
        private final ProjectClasses classes;
        private final Map<MethodDeclaration, Map<Integer, List<Use>>> reads = new IdentityHashMap<>();
        private final Map<MethodDeclaration, Map<Integer, Boolean>> writes = new IdentityHashMap<>();

        public Summaries(CallGraph graph, ProjectClasses classes) {
            this.graph = graph;
            this.classes = classes;
        }

        private List<MethodDeclaration> bodies(MethodCallExpr call) {
            return graph.targetsOf(call).stream().filter(target -> target.getBody().isPresent()).toList();
        }

        /**
         * @return запросы метода, у которых каждый аргумент - параметр метода как есть либо постоянное значение
         */
        public List<Use> readsOf(MethodDeclaration method, int depth) {
            Map<Integer, List<Use>> levels = reads.computeIfAbsent(method, ignored -> new HashMap<>());
            List<Use> known = levels.get(depth);
            if (known != null) {
                return known;
            }
            List<Use> result = new ArrayList<>();
            // Глубина убывает при каждом вызове. Короткий обход не заменяет полную сводку.
            levels.put(depth, result);
            Map<String, Integer> parameters = new HashMap<>();
            for (int index = 0; index < method.getParameters().size(); index++) {
                String name = method.getParameter(index).getNameAsString();
                if (!isAssigned(method, name)) {
                    parameters.put(name, index);
                }
            }
            if (parameters.isEmpty()) {
                return result;
            }
            Function<Expression, Optional<String>> naming = argument -> {
                Expression value = Nodes.unwrap(argument);
                if (value.isNameExpr() && parameters.containsKey(value.asNameExpr().getNameAsString())) {
                    return Optional.of(PARAMETER + parameters.get(value.asNameExpr().getNameAsString()));
                }
                return fixedValue(value);
            };
            for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                if (call.findAncestor(MethodDeclaration.class).orElse(null) != method) {
                    continue;
                }
                for (Use use : usesAt(call, depth, naming)) {
                    if (use.arguments().stream().anyMatch(argument -> argument.startsWith(PARAMETER))) {
                        result.add(use);
                    }
                }
            }
            return result;
        }

        /**
         * @param naming как обозначить аргумент в месте вызова; пусто - значение по коду не назвать
         * @return запросы, которые выполняет вызов, с аргументами в обозначениях вызывающего кода
         */
        public List<Use> usesAt(MethodCallExpr call, int depth, Function<Expression, Optional<String>> naming) {
            List<MethodDeclaration> targets = bodies(call);
            if (targets.isEmpty()) {
                return directQuery(call, this)
                        .flatMap(query -> name(queryArguments(call), naming)
                                .map(names -> new Use(query, names, ReadConditions.at(call, naming))))
                        .filter(use -> use.conditions().possible())
                        .map(List::of)
                        .orElse(List.of());
            }
            // Несколько реализаций: какая из них выполнится, по коду не видно
            if (targets.size() != 1 || depth == 0
                    || targets.get(0).getParameters().size() != call.getArguments().size()) {
                return List.of();
            }
            MethodDeclaration target = targets.getFirst();
            if (cached(call, target)) {
                return List.of();
            }
            List<Use> uses = new ArrayList<>();
            List<Use> innerReads = readsOf(target, depth - 1);
            if (innerReads.isEmpty()) {
                return List.of();
            }
            ReadConditions outer = ReadConditions.at(call, naming);
            for (Use inner : innerReads) {
                List<String> names = new ArrayList<>();
                for (String argument : inner.arguments()) {
                    Optional<String> name = argument.startsWith(PARAMETER)
                            ? naming.apply(call.getArgument(Integer.parseInt(argument.substring(PARAMETER.length()))))
                            : Optional.of(argument);
                    if (name.isEmpty()) {
                        names = null;
                        break;
                    }
                    names.add(name.get());
                }
                if (names != null) {
                    Query query = inner.query();
                    if (query.identityLookup() && (TransactionScopes.leavesTransaction(call, target)
                            || !TransactionFacts.namedManager(target).isBlank() || invalidatesContext(target))) {
                        query = query.separateContext();
                    }
                    ReadConditions conditions = inner.conditions().bind(call, naming).and(outer);
                    if (conditions.possible()) {
                        uses.add(new Use(query, names, conditions));
                    }
                }
            }
            return uses;
        }

        public boolean writesIn(MethodDeclaration method, int depth) {
            Map<Integer, Boolean> levels = writes.computeIfAbsent(method, ignored -> new HashMap<>());
            Boolean known = levels.get(depth);
            if (known != null) {
                return known;
            }
            boolean result = false;
            for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                if (isWrite(call) || depth > 0 && bodies(call).stream().anyMatch(target -> writesIn(target, depth - 1))) {
                    result = true;
                    break;
                }
            }
            levels.put(depth, result);
            return result;
        }

        private boolean writes(MethodCallExpr call) {
            return isWrite(call) || bodies(call).stream().anyMatch(target -> writesIn(target, CALL_DEPTH));
        }
    }

    @Override
    public String code() {
        return RuleCodes.REPEATED_QUERY_ACROSS_CALLS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет два вызова подряд, внутри которых выполняется один и тот же запрос с теми же"
                + " аргументами: значение читается из базы повторно в разных методах";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        Summaries summaries = new Summaries(CallGraph.of(sourceFiles), ProjectClasses.of(sourceFiles));
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            if (TestPaths.isTest(sourceFile.path())) {
                continue;
            }
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                if (method.getBody().isPresent() && !TestClasses.isInside(method)) {
                    check(sourceFile, method, summaries, violations);
                }
            }
        }
        violations.sort((left, right) -> left.file().equals(right.file())
                ? Integer.compare(left.line(), right.line())
                : left.file().compareTo(right.file()));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    private void check(SourceFile sourceFile, MethodDeclaration method, Summaries summaries,
                       List<Violation> violations) {
        List<Reads> sites = new ArrayList<>();
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (call.findAncestor(MethodDeclaration.class).filter(owner -> owner == method).isEmpty()) {
                continue;
            }
            Map<String, Use> uses = new LinkedHashMap<>();
            for (Use use : summaries.usesAt(call, CALL_DEPTH, this::variableOrFixedValue)) {
                // Запрос из одних постоянных значений от переменных метода не зависит - сравнивать нечего
                if (!use.variables().isEmpty()) {
                    uses.merge(use.key(), use, Use::alternative);
                }
            }
            if (!uses.isEmpty()) {
                sites.add(new Reads(call, uses, !summaries.bodies(call).isEmpty()));
            }
        }
        Set<MethodCallExpr> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int later = 1; later < sites.size(); later++) {
            for (int earlier = 0; earlier < later; earlier++) {
                Reads first = sites.get(earlier);
                Reads second = sites.get(later);
                // Два запроса прямо в методе показывает jr:512
                if (!first.indirect() && !second.indirect() || reported.contains(second.site())) {
                    continue;
                }
                Optional<Use> repeat = second.uses().entrySet().stream()
                        .filter(entry -> first.uses().containsKey(entry.getKey()))
                        .filter(entry -> first.uses().get(entry.getKey()).conditions()
                                .compatible(entry.getValue().conditions()))
                        .map(Map.Entry::getValue)
                        .findFirst();
                if (repeat.isEmpty() || !runOneAfterAnother(first.site(), second.site())
                        || repeat.get().variables().stream().anyMatch(variable -> isAssigned(method, root(variable)))
                        || changesBetween(method, first.site(), second.site(), summaries)) {
                    continue;
                }
                Query query = repeat.get().query();
                if (query.identityLookup() && first.uses().get(repeat.get().key()).query().identityLookup()
                        && TransactionScopes.isInTransaction(first.site(), summaries.graph)
                        && TransactionScopes.isInTransaction(second.site(), summaries.graph)
                        && !invalidatesContext(method)) {
                    continue;
                }
                reported.add(second.site());
                List<String> variables = repeat.get().variables();
                boolean exact = (!first.indirect() || summaries.graph.isExact(first.site()))
                        && (!second.indirect() || summaries.graph.isExact(second.site()));
                String guard = repeat.get().conditions().guard();
                if (guard.isEmpty()) {
                    guard = first.uses().get(repeat.get().key()).conditions().guard();
                }
                String condition = guard.isEmpty() ? "" : " Чтение зависит от проверки в " + guard + ".";
                Violation violation = violation(sourceFile, second.site(),
                        "'" + title(second.site()) + "' может повторить запрос '" + query.title() + "' "
                                + (variables.size() == 1 ? "с тем же '" : "с теми же '")
                                + String.join("', '", variables) + "', что и '" + title(first.site())
                                + "' (строка " + line(first.site()) + ")." + condition + " Если оба вызова читают одни и те же"
                                + " данные и обновлять их не требуется, передайте результат первого чтения.")
                        .withLevel(BY_KEY.contains(query.name()) ? ErrorLevel.INFO : errorLevel());
                // Цель вызова угадана по именам: тот ли метод выполнится, анализ не уверен
                violations.add(exact && guard.isEmpty() ? violation : violation.withConfidence(Confidence.SUSPICION));
            }
        }
    }

    // Аргументы, от которых зависит ответ: у JdbcTemplate первый аргумент - текст запроса, он уже часть самого запроса
    private List<Expression> queryArguments(MethodCallExpr call) {
        boolean isJdbc = call.getScope().filter(JdbcBatches::isJdbcTemplate).isPresent();
        return isJdbc
                ? call.getArguments().subList(1, call.getArguments().size())
                : call.getArguments();
    }

    private Optional<List<String>> name(List<Expression> arguments, Function<Expression, Optional<String>> naming) {
        List<String> names = new ArrayList<>();
        for (Expression argument : arguments) {
            Optional<String> name = naming.apply(argument);
            if (name.isEmpty()) {
                return Optional.empty();
            }
            names.add(name.get());
        }
        return Optional.of(names);
    }

    // В проверяемом методе аргумент - переменная, цепочка геттеров от нее либо постоянное значение
    private Optional<String> variableOrFixedValue(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        Expression root = value;
        while (root.isMethodCallExpr() && root.asMethodCallExpr().getArguments().isEmpty()
                && GETTER.matcher(root.asMethodCallExpr().getNameAsString()).matches()
                && root.asMethodCallExpr().getScope().isPresent()) {
            root = Nodes.unwrap(root.asMethodCallExpr().getScope().get());
        }
        if (root.isNameExpr() && LocalTypes.isLocal(root, root.asNameExpr().getNameAsString())) {
            return Optional.of(value.toString());
        }
        return fixedValue(value);
    }

    // Литерал, константа, X.class, ссылка на метод, поле объекта: значение, которое от вызова к вызову не меняется
    private Optional<String> fixedValue(Expression value) {
        if (value.isLambdaExpr()) {
            return Optional.of(FIXED + "lambda");
        }
        boolean usesLocals = value.findAll(NameExpr.class).stream()
                .anyMatch(name -> LocalTypes.isLocal(name, name.getNameAsString()));
        return usesLocals || !value.findAll(MethodCallExpr.class).stream().allMatch(this::isFactory)
                ? Optional.empty()
                : Optional.of(FIXED + value);
    }

    // PageRequest.of(0, 10), Sort.by("name"): вызов у класса, а не у объекта с состоянием
    private boolean isFactory(MethodCallExpr call) {
        return call.getScope()
                .map(Nodes::unwrap)
                .filter(scope -> scope.isNameExpr() && Character.isUpperCase(scope.asNameExpr().getNameAsString().charAt(0))
                        || scope.isMethodCallExpr())
                .isPresent();
    }

    // order.getClient().getId() -> order
    private String root(String variable) {
        int dot = variable.indexOf('.');
        return dot < 0 ? variable : variable.substring(0, dot);
    }

    // Оба вызова - операторы одного блока вне лямбд: выполняются один за другим, а не в разных ветках
    private boolean runOneAfterAnother(MethodCallExpr first, MethodCallExpr second) {
        Optional<Statement> firstStatement = first.findAncestor(Statement.class);
        Optional<Statement> secondStatement = second.findAncestor(Statement.class);
        if (firstStatement.isEmpty() || secondStatement.isEmpty() || firstStatement.get() == secondStatement.get()) {
            return false;
        }
        Node firstBlock = firstStatement.get().getParentNode().orElse(null);
        return firstBlock instanceof BlockStmt && firstBlock == secondStatement.get().getParentNode().orElse(null)
                && first.findAncestor(LambdaExpr.class).isEmpty() && second.findAncestor(LambdaExpr.class).isEmpty()
                && Loops.enclosingIteration(first).orElse(null) == Loops.enclosingIteration(second).orElse(null)
                // Вызов в условии или в теле вложенного оператора выполняется не всегда
                && isOwnExpression(first, firstStatement.get()) && isOwnExpression(second, secondStatement.get());
    }

    // Оператор-выражение, объявление переменной или return: вызов выполняется всякий раз, когда выполняется оператор
    private boolean isOwnExpression(MethodCallExpr call, Statement statement) {
        return statement.isExpressionStmt() || statement.isReturnStmt()
                || statement.isIfStmt() && Nodes.isInside(call, statement.asIfStmt().getCondition());
    }

    // Первый вызов или что-то между вызовами пишет в базу - второй запрос может вернуть другое
    private boolean changesBetween(MethodDeclaration method, MethodCallExpr first, MethodCallExpr second,
                                   Summaries summaries) {
        if (summaries.writes(first)) {
            return true;
        }
        int from = position(first);
        int to = position(second);
        return method.findAll(MethodCallExpr.class).stream()
                .filter(call -> call != first && call != second && position(call) > from && position(call) < to)
                .anyMatch(summaries::writes);
    }

    private boolean isAssigned(MethodDeclaration method, String name) {
        return method.findAll(AssignExpr.class).stream()
                .anyMatch(assignment -> assignment.getTarget().isNameExpr()
                        && assignment.getTarget().asNameExpr().getNameAsString().equals(name));
    }

    // userRepository.findByEmail(email) у интерфейса Spring Data либо jdbcTemplate.queryForObject(sql, ..., key)
    public Optional<Query> directQuery(MethodCallExpr call, Summaries summaries) {
        String name = call.getNameAsString();
        if (call.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression scope = call.getScope().get();
        if (JdbcBatches.isJdbcTemplate(scope) && name.startsWith(JDBC_QUERY_PREFIX) && !call.getArguments().isEmpty()) {
            String owner = call.findAncestor(MethodDeclaration.class).map(this::qualifiedName).orElse("");
            return Optional.of(new Query(owner + "#" + call.getArgument(0), owner, name, false));
        }
        if (!READ.matcher(name).matches() || CHANGING.matcher(name).find()) {
            return Optional.empty();
        }
        // Без classpath поле UserRepository users определяется по исходнику интерфейса, а не по имени users.
        Optional<ClassOrInterfaceDeclaration> repository = RepositoryEntities.repositoryOf(scope, summaries.classes);
        if (repository.filter(repo -> Queries.isSpringDataRepository(repo, summaries.classes)).isPresent()
                || Repositories.isRepositoryCall(call)) {
            MethodDeclaration declared = summaries.graph.declarationOf(call).orElse(null);
            if (declared != null && cached(call, declared)) {
                return Optional.empty();
            }
            String receiver = LocalTypes.typeOf(scope).orElseGet(() -> MethodCalls.receiverName(scope));
            boolean identityLookup = BY_KEY.contains(name)
                    && repository
                            .filter(repo -> repo.getExtendedTypes().stream()
                                    .anyMatch(parent -> parent.getNameAsString().equals("JpaRepository")))
                            .isPresent()
                    && (declared == null || !Annotations.hasAny(declared, Set.of("Query", "Lock", "EntityGraph"))
                            && !TransactionScopes.leavesTransaction(call, declared));
            return Optional.of(new Query(receiver + "." + name, receiver + "." + name, name, identityLookup));
        }
        return Optional.empty();
    }

    public boolean invalidatesContext(MethodDeclaration method) {
        return method.findFirst(MethodCallExpr.class, call ->
                Set.of("clear", "detach", "evict", "close").contains(call.getNameAsString())
                        && call.getScope().flatMap(LocalTypes::typeOf)
                                .filter(Set.of("EntityManager", "Session")::contains).isPresent()).isPresent();
    }

    /** Один метод могут вызвать напрямую и через прокси. Ответ из кеша возможен только во втором случае. */
    public boolean cached(MethodCallExpr call, MethodDeclaration target) {
        if (!(target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !TransactionScopes.throughProxy(call, target)) {
            return false;
        }
        Optional<AnnotationExpr> advice = ProxyAnnotations.advice(target, owner, Set.of(CACHEABLE),
                ProjectDeclarations.of(target).ancestors(owner));
        return advice.filter(a -> !"false".equalsIgnoreCase(Evidence.member(a, "condition").trim())
                && !"true".equalsIgnoreCase(Evidence.member(a, "unless").trim())).isPresent();
    }

    private boolean isWrite(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (call.getScope().isEmpty()) {
            return false;
        }
        if (PLAIN_WRITES.contains(name)) {
            return true;
        }
        if (JdbcBatches.isJdbcTemplate(call.getScope().get())) {
            return JDBC_WRITES.contains(name);
        }
        return Repositories.isRepositoryCall(call) && !READ.matcher(name).matches();
    }

    private String qualifiedName(MethodDeclaration method) {
        return method.findAncestor(TypeDeclaration.class)
                .map(type -> ((TypeDeclaration<?>) type).getNameAsString() + ".")
                .orElse("") + method.getNameAsString();
    }

    private String title(MethodCallExpr call) {
        return call.getScope().map(scope -> scope + ".").orElse("") + call.getNameAsString() + "(...)";
    }

    private int line(Node node) {
        return node.getBegin().map(position -> position.line).orElse(0);
    }

    private int position(Node node) {
        return node.getBegin().map(position -> position.line * 10_000 + position.column).orElse(0);
    }
}
