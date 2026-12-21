package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.IfStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DerivedQueries;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.NewObjects;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * "Проверил, что такой записи нет, - вставил": между проверкой и вставкой успевает пройти другой запрос.
 * Спасает только уникальное ограничение в базе, поэтому код сверяется со схемой из миграций.
 */
@Component
public class CheckThenInsertWithoutUniqueRule extends AbstractContextRule {
    private static final Set<String> SAVE_METHODS = Set.of("save", "saveAndFlush", "saveAll", "saveAllAndFlush");
    private static final Set<String> PRESENCE_CHECKS = Set.of("isPresent", "isEmpty", "ifPresent", "ifPresentOrElse");
    private static final Set<String> KEY_ANNOTATIONS = Set.of("Id", "EmbeddedId", "NaturalId");
    private static final String TABLE = "Table";
    private static final String UNIQUE_CONSTRAINT = "UniqueConstraint";
    private static final String UNIQUE = "unique";
    private static final String TRUE = "true";
    private static final String SERIALIZABLE = "SERIALIZABLE";
    private static final Set<String> LOCK_METHODS = Set.of("lock", "tryLock", "lockInterruptibly");
    private static final Pattern DUPLICATE_EXCEPTION = Pattern.compile(
            ".*(DataIntegrityViolation|DuplicateKey|ConstraintViolation).*");

    @Override
    public String code() {
        return RuleCodes.CHECK_THEN_INSERT_WITHOUT_UNIQUE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сверяет код со схемой БД и ищет вставку после проверки существования, не подкрепленную уникальным ограничением";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        DbSchema schema = DbSchema.of(context);
        DerivedQueries.EntityFields entities = DerivedQueries.EntityFields.of(context);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : context.sources()) {
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                if (method.getBody().isPresent() && !method.isSynchronized()) {
                    check(sourceFile, method, schema, entities, violations);
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }

    private void check(
            SourceFile sourceFile, MethodDeclaration method, DbSchema schema, DerivedQueries.EntityFields entities,
            List<Violation> violations) {
        List<MethodCallExpr> calls = method.findAll(MethodCallExpr.class);
        Map<String, List<MethodCallExpr>> saves = savesByRepository(calls);
        if (saves.isEmpty() || isProtected(method, calls)) {
            return;
        }
        for (MethodCallExpr check : calls) {
            Optional<DerivedQueries.Query> query = DerivedQueries.parse(check.getNameAsString());
            if (query.isEmpty() || !Repositories.isRepositoryCall(check) || !isGuard(check, query.get(), method)) {
                continue;
            }
            // Условие сложнее равенства по всем полям - не проверка "есть ли запись с этим значением"
            Optional<List<String>> properties = query.get().equalityProperties();
            if (properties.isEmpty()) {
                continue;
            }
            Expression repository = check.getScope().orElseThrow();
            boolean existence = query.get().isExistenceCheck();
            Optional<MethodCallExpr> save = saves.getOrDefault(MethodCalls.receiverName(repository), List.of()).stream()
                    .filter(call -> isInsertAfter(call, check))
                    // После existsBy сохраняют заведомо новое; после findBy запись могли найти и обновить -
                    // вставкой считается только сохранение объекта, созданного здесь же
                    .filter(call -> existence || NewObjects.isNew(call.getArgument(0)))
                    .findFirst();
            if (save.isEmpty()) {
                continue;
            }
            Optional<ClassOrInterfaceDeclaration> entity = RepositoryEntities.entityOf(repository, entities.classes());
            if (entity.isEmpty()) {
                continue;
            }
            describeProblem(entity.get(), properties.get(), schema, entities, check, save.get()).ifPresent(problem -> violations.add(
                    violation(sourceFile, check,
                            "Проверка '" + check.getNameAsString() + "' и следом '"
                                    + MethodCalls.receiverName(save.get().getScope().get()) + "."
                                    + save.get().getNameAsString() + "(...)'. Проверка и запись могут выполняться конкурентно. "
                                    + problem.text() + ". Проверьте уникальность бизнес-ключа и обработку конфликта вставки")
                            .withConfidence(problem.confidence())));
        }
    }

    /**
     * @param text       что не так с защитой от дубликата
     * @param confidence уверенность: по схеме из миграций отсутствие ограничения видно точно, без нее - нет
     */
    public record Problem(String text, Confidence confidence) {
    }

    private Optional<Problem> describeProblem(
            ClassOrInterfaceDeclaration entity, List<String> properties, DbSchema schema, DerivedQueries.EntityFields entities,
            MethodCallExpr check, MethodCallExpr save) {
        DerivedQueries.PropertyIndex fields = entities.forEntity(entity);
        List<String> columns = new ArrayList<>();
        for (String property : properties) {
            Optional<EntityMapping.MappedField> field = fields.fieldOf(property);
            // Свойство не нашлось среди полей с колонками (вложенное, унаследованное): судить не о чем
            if (field.isEmpty() || Annotations.hasAny(field.get().field(), KEY_ANNOTATIONS) || isDeclaredUnique(field.get())) {
                return Optional.empty();
            }
            columns.add(field.get().column());
        }
        if (isUniqueByTableAnnotation(entity, columns)) {
            return Optional.empty();
        }

        String where = String.join(", ", columns);
        Optional<DbSchema.Table> table = EntityMapping.tableName(entity, entities.classes()).flatMap(schema.visibleFrom(entity)::find)
                .filter(found -> !found.isOpaque());
        if (table.isEmpty()) {
            return Optional.of(new Problem(
                    "Уникального ограничения на " + where + " у сущности '" + entity.getNameAsString()
                            + "' не объявлено, а миграций для ее таблицы в проекте нет", Confidence.SUSPICION));
        }
        if (table.get().isUnique(columns)) {
            return Optional.empty();
        }
        Optional<RelatedUniqueKeys.Copy> copy = RelatedUniqueKeys.detect(
                check, save, properties, entity, entities, schema, table.get());
        if (copy.isPresent()) {
            if (copy.get().required()) {
                return Optional.empty();
            }
            return Optional.of(new Problem("Столбец " + copy.get().column() + " таблицы '" + table.get().name()
                    + "' имеет уникальный индекс, но допускает NULL. При NULL он может не защитить от дублирования "
                    + where, Confidence.SUSPICION));
        }
        return Optional.of(new Problem("В миграциях для таблицы '" + table.get().name()
                + "' не найдено уникальное ограничение на " + where
                + ". Учитывайте дополнительные условия запроса и область уникальности", Confidence.PROBABLE));
    }

    private boolean isDeclaredUnique(EntityMapping.MappedField field) {
        return field.mapping()
                .flatMap(mapping -> Queries.member(mapping, UNIQUE))
                .filter(value -> TRUE.equals(value.toString()))
                .isPresent();
    }

    // @Table(uniqueConstraints = @UniqueConstraint(columnNames = {"email", "tenant_id"}))
    private boolean isUniqueByTableAnnotation(ClassOrInterfaceDeclaration entity, List<String> columns) {
        Set<String> wanted = new LinkedHashSet<>();
        columns.forEach(column -> wanted.add(loose(column)));
        Optional<AnnotationExpr> table = Annotations.find(entity, TABLE);
        if (table.isEmpty()) {
            return false;
        }
        return table.get().findAll(AnnotationExpr.class).stream()
                .filter(annotation -> UNIQUE_CONSTRAINT.equals(annotation.getName().getIdentifier()))
                .map(annotation -> annotation.findAll(StringLiteralExpr.class).stream()
                        .map(literal -> loose(literal.getValue()))
                        .toList())
                .anyMatch(key -> !key.isEmpty() && wanted.containsAll(key));
    }

    private String loose(String name) {
        return DbSchema.name(name).replace("_", "");
    }

    // existsBy... и countBy... - сами по себе проверка; findBy... считается проверкой, когда смотрят,
    // нашлось ли что-нибудь, а не работают с найденным
    private boolean isGuard(MethodCallExpr check, DerivedQueries.Query query, MethodDeclaration method) {
        if (query.isExistenceCheck()) {
            return true;
        }
        boolean checkedInline = check.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr outer && PRESENCE_CHECKS.contains(outer.getNameAsString()))
                .isPresent();
        if (checkedInline) {
            return true;
        }
        Optional<String> variable = check.findAncestor(VariableDeclarator.class).map(VariableDeclarator::getNameAsString);
        return variable.isPresent() && method.findAll(IfStmt.class).stream()
                .map(statement -> statement.getCondition().toString())
                .anyMatch(condition -> isPresenceCondition(condition, variable.get()));
    }

    private boolean isPresenceCondition(String condition, String variable) {
        return condition.contains(variable + ".isPresent()") || condition.contains(variable + ".isEmpty()")
                || condition.contains(variable + " == null") || condition.contains(variable + " != null");
    }

    // Сохраняем исходный порядок кандидатов для каждого репозитория.
    private Map<String, List<MethodCallExpr>> savesByRepository(List<MethodCallExpr> calls) {
        Map<String, List<MethodCallExpr>> saves = new HashMap<>();
        for (MethodCallExpr call : calls) {
            if (SAVE_METHODS.contains(call.getNameAsString()) && call.getScope().isPresent()
                    && !call.getArguments().isEmpty()) {
                String receiver = MethodCalls.receiverName(call.getScope().get());
                saves.computeIfAbsent(receiver, ignored -> new ArrayList<>()).add(call);
            }
        }
        return saves;
    }

    // После проверки сохраняют новую запись. Найденную запись могли просто обновить.
    private boolean isInsertAfter(MethodCallExpr call, MethodCallExpr check) {
        boolean after = call.getBegin().isPresent() && check.getEnd().isPresent()
                && call.getBegin().get().isAfter(check.getEnd().get());
        if (!after) {
            return false;
        }
        Optional<String> found = check.findAncestor(VariableDeclarator.class).map(VariableDeclarator::getNameAsString);
        boolean savesFound = found.isPresent() && call.getArgument(0).findAll(NameExpr.class).stream()
                .anyMatch(name -> name.getNameAsString().equals(found.get()))
                || found.isPresent() && isName(call.getArgument(0), found.get());
        return !savesFound;
    }

    private boolean isName(Expression expression, String name) {
        return expression.isNameExpr() && expression.asNameExpr().getNameAsString().equals(name);
    }

    // Гонку уже учли: транзакция упорядочивает запросы, метод работает под блокировкой либо дубликат ловят
    // по ошибке базы
    private boolean isProtected(MethodDeclaration method, List<MethodCallExpr> calls) {
        boolean serializable = TransactionalAnnotations.findEffective(method)
                .filter(annotation -> annotation.toString().contains(SERIALIZABLE))
                .isPresent();
        boolean locked = calls.stream().anyMatch(call -> LOCK_METHODS.contains(call.getNameAsString()));
        return serializable || locked || method.findAll(CatchClause.class).stream()
                .anyMatch(clause -> DUPLICATE_EXCEPTION.matcher(clause.getParameter().getType().asString()).matches());
    }
}
