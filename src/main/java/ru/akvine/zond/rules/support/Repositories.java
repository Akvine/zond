package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectSubtypes;
import ru.akvine.zond.loaders.TypeImports;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@UtilityClass
public class Repositories {
    private final static String REPOSITORY_ANNOTATION = "Repository";

    // Имя объекта либо типа: userRepository, orderDao, JpaRepository
    private static final Set<String> SPRING_DATA = Set.of(
            "JpaRepository", "CrudRepository", "ListCrudRepository", "PagingAndSortingRepository",
            "ListPagingAndSortingRepository", "MongoRepository");

    private final static Pattern REPOSITORY = Pattern.compile(".*(repository|repo|dao)$", Pattern.CASE_INSENSITIVE);

    private final static Pattern REPOSITORY_ACTION = Pattern.compile(
            "(clone|create|open|init|build|delete|remove|add|register|update|fork|sync|scan|import|export|configure)"
                    + "\\w*(Repository|Repo)");

    // USER_REPOSITORY - константа, а не внедренный бин
    private final static Pattern CONSTANT_NAME = Pattern.compile("^[A-Z][A-Z0-9_]*$");
    private final static String PACKAGE_SEPARATOR = ".";
    private final static DataKey<Boolean> PERSISTENCE_CODE = new DataKey<>() {
    };
    private final static DataKey<Boolean> OWN_NON_STORAGE = new DataKey<>() {
    };
    private final static Object PERSISTENCE_LOCK = new Object();

    // Признаки хранилища у своего типа: предок из Spring Data или MyBatis, аннотации, импорты, клиенты БД в полях
    private final static Pattern STORAGE_PARENT = Pattern.compile(".*(Repository|Repo|Dao|DAO|Mapper)$");
    private final static Pattern DAO_NAME = Pattern.compile(".*(Dao|DAO)$");
    // Поле-репозиторий, которому адаптер отдает вызовы. ObjectMapper из Jackson сюда не подходит
    private final static Pattern DELEGATE = Pattern.compile(".*(Repository|Dao|DAO)$");
    // Сколько наследников и реализаций просматривать в глубину
    private final static int MAX_SUBTYPES = 50;
    private final static Set<String> STORAGE_ANNOTATIONS = Set.of(
            "Repository", "RepositoryDefinition", "Mapper", "Transactional", "Query", "Modifying", "Select", "Insert",
            "Update", "Delete", "Procedure", "SqlQuery", "SqlUpdate");
    private final static List<String> STORAGE_PACKAGES = List.of(
            "jakarta.persistence", "javax.persistence", "org.springframework.data", "org.springframework.jdbc",
            "org.springframework.r2dbc", "org.springframework.orm", "org.hibernate", "java.sql", "javax.sql",
            "org.jooq", "org.apache.ibatis", "org.mybatis", "io.r2dbc", "org.jdbi", "com.mongodb", "io.ebean",
            "com.querydsl", "io.vertx.sqlclient", "com.datastax");
    private final static Set<String> STORAGE_CLIENTS = Set.of(
            "JdbcTemplate", "NamedParameterJdbcTemplate", "JdbcClient", "EntityManager", "Session", "SessionFactory",
            "DataSource", "Connection", "DSLContext", "MongoTemplate", "ReactiveMongoTemplate", "SqlSession",
            "SqlSessionTemplate", "R2dbcEntityTemplate", "DatabaseClient", "Jdbi", "Handle", "JPAQueryFactory");
    // Spring Data допускает описание предмета до By, например findActiveProductBySku.
    // Более широкий синтаксис используем только при подтверждённом типе репозитория.
    private static final Pattern DERIVED_METHOD = Pattern.compile(
            "(?:find|get|read|query|search|stream|count|exists|delete|remove)[A-Z][\\p{javaJavaIdentifierPart}]*By[A-Z].*");

    // findByEmail, countAllByStatus, deleteById, save: так называют методы запросов
    private final static Pattern QUERY_METHOD = Pattern.compile(
            "(find|get|read|query|search|stream|count|exists|delete|remove)(All|Distinct|First|Top\\d*)?By[A-Z].*"
                    + "|save|saveAll|saveAndFlush|findById|findAll|findAllById|getById|getReferenceById|existsById"
                    + "|deleteById|deleteAll|insert|persist|merge|upsert");

    /**
     * Хранилище, с которым работает репозиторий: от него зависит, есть ли у записи транзакция
     */
    public enum Store {
        // JPA, JDBC, R2DBC, Neo4j и все, о чем ничего не известно
        TRANSACTIONAL,
        // Транзакции есть только на наборе реплик и только с объявленным MongoTransactionManager
        MONGO,
        // Cassandra, Elasticsearch, Redis, DynamoDB: @Transactional на них не действует
        NON_TRANSACTIONAL
    }

    private final static Pattern NON_TRANSACTIONAL_IMPORT = Pattern.compile(
            "org\\.springframework\\.data\\.(cassandra|elasticsearch|redis|keyvalue|solr|aerospike)\\..*"
                    + "|com\\.datastax\\..*|co\\.elastic\\..*|org\\.elasticsearch\\..*|org\\.opensearch\\..*"
                    + "|redis\\.clients\\..*|io\\.lettuce\\..*|org\\.redisson\\..*"
                    + "|software\\.amazon\\.awssdk\\.(services|enhanced)\\.dynamodb.*"
                    + "|com\\.amazonaws\\.services\\.dynamodbv2\\..*"
                    + "|org\\.socialsignin\\.spring\\.data\\.dynamodb\\..*");
    private final static Pattern MONGO_IMPORT = Pattern.compile(
            "org\\.springframework\\.data\\.mongodb\\..*|com\\.mongodb\\..*|org\\.bson\\..*");

    /**
     * @param declarations интерфейс репозитория и его сущность
     * @return хранилище, судя по импортам файлов, где они объявлены: {@code CrudRepository<Person, String>} сам о
     * хранилище не говорит, а {@code @RedisHash} у Person - говорит
     */
    public Store storeOf(List<? extends Node> declarations) {
        Store store = Store.TRANSACTIONAL;
        for (Node declaration : declarations) {
            List<String> imports = declaration.findCompilationUnit().stream()
                    .flatMap(unit -> unit.getImports().stream())
                    .map(ImportDeclaration::getNameAsString)
                    .toList();
            if (imports.stream().anyMatch(name -> NON_TRANSACTIONAL_IMPORT.matcher(name).matches())) {
                return Store.NON_TRANSACTIONAL;
            }
            if (imports.stream().anyMatch(name -> MONGO_IMPORT.matcher(name).matches())) {
                store = Store.MONGO;
            }
        }
        return store;
    }

    public boolean isRepository(String receiver) {
        return REPOSITORY.matcher(receiver).matches() && !CONSTANT_NAME.matcher(receiver).matches();
    }

    /**
     * @return true для вызова вида userRepository.findById(...)
     */
    public boolean isRepositoryCall(MethodCallExpr call) {
        return call.getScope().filter(receiver -> isRepositoryObject(receiver, call.getNameAsString())).isPresent();
    }

    /**
     * @return true, если репозиторий опознан по типу - своему, предка или по аннотации @Repository, - а не по
     * имени объекта. Имя - слабая улика: {@code repository} бывает и узлом дерева, и хранилищем кода
     */
    public boolean isRepositoryByType(MethodCallExpr call) {
        return call.getScope()
                .filter(scope -> Types.annotations(scope).contains(REPOSITORY_ANNOTATION)
                        || Types.matches(scope, type -> REPOSITORY.matcher(type).matches()).orElse(false)
                        || LocalTypes.typeOf(scope).filter(type -> REPOSITORY.matcher(type).matches()).isPresent()
                        || SpringDataTypes.receiver(scope))
                .isPresent();
    }

    /**
     * @return true для ссылки вида userRepository::findById
     */
    public boolean isRepositoryReference(MethodReferenceExpr reference) {
        String receiver = MethodReferences.receiverName(reference);
        if (receiver.isEmpty()) {
            return false;
        }
        // Тип поля говорит точнее, чем его имя: OrderRepository orders
        return LocalTypes.findDeclaration(reference, receiver)
                .map(declaration -> SpringDataTypes.declaration(declaration)
                        || LocalTypes.declaredType(declaration).filter(type -> REPOSITORY.matcher(type).matches()).isPresent())
                .orElseGet(() -> isRepository(receiver));
    }

    // По типу: сам он либо его предок - репозиторий (interface Users extends JpaRepository), либо на нем @Repository.
    // Если тип неизвестен - по имени объекта
    private boolean isRepositoryObject(Expression scope, String method) {
        if (Types.annotations(scope).contains(REPOSITORY_ANNOTATION)) {
            return true;
        }
        if ((QUERY_METHOD.matcher(method).matches() || DERIVED_METHOD.matcher(method).matches())
                && SpringDataTypes.receiver(scope)) {
            return true;
        }
        boolean looksLikeRepository = Types.matches(scope, type -> REPOSITORY.matcher(type).matches())
                .orElseGet(() -> (isRepository(MethodCalls.receiverName(scope))
                        || LocalTypes.typeOf(scope).filter(type -> SPRING_DATA.contains(type)
                        || REPOSITORY.matcher(type).matches() && QUERY_METHOD.matcher(method).matches()).isPresent())
                        && !isLibraryType(scope)
                        && !isDeclaredAsOtherType(scope)
                        && (!Nodes.unwrap(scope).isMethodCallExpr() || isPersistenceFile(scope)));
        // Дорогие проверки - только для того, что уже похоже на репозиторий
        return looksLikeRepository && !isRepositoryAction(scope) && !isTypeReference(scope)
                && !isOwnNonStorageType(scope);
    }

    // Git.cloneRepository().setURI(url), github.createRepository(name).setPrivate(true): метод не отдает бин
    // с запросами к БД, а делает что-то с хранилищем кода или артефактов
    private boolean isRepositoryAction(Expression scope) {
        Expression unwrapped = Nodes.unwrap(scope);
        return unwrapped.isMethodCallExpr()
                && REPOSITORY_ACTION.matcher(unwrapped.asMethodCallExpr().getNameAsString()).matches();
    }

    // Repository.assertSnapshotMetaThread(): статический метод типа, а не обращение к бину
    private boolean isTypeReference(Expression scope) {
        return scope.isNameExpr() && Character.isUpperCase(scope.asNameExpr().getNameAsString().charAt(0))
                && !CONSTANT_NAME.matcher(scope.asNameExpr().getNameAsString()).matches()
                && LocalTypes.findDeclaration(scope).isEmpty();
    }

    /**
     * Тип объявлен в проекте, и ни он, ни его предки с хранилищем не связаны: Repository снапшотов в
     * Elasticsearch, record ProjectRepo, IWorkflowRepository с кешем в памяти. Порт гексагональной архитектуры
     * (interface UserRepository { Optional<User> findById(Long id); }) узнаем по методам запросов либо по реализации
     */
    private boolean isOwnNonStorageType(Expression scope) {
        Optional<TypeDeclaration<?>> type = Types.projectType(scope);
        if (type.isEmpty()) {
            return false;
        }
        // Ответ один на тип: иерархию не разбираем заново для каждого вызова
        synchronized (PERSISTENCE_LOCK) {
            if (type.get().containsData(OWN_NON_STORAGE)) {
                return type.get().getData(OWN_NON_STORAGE);
            }
        }
        boolean storageParent = Types.libraryHierarchy(scope).stream()
                .anyMatch(name -> STORAGE_PARENT.matcher(name).matches());
        boolean nonStorage = !storageParent
                && Types.projectHierarchy(scope).stream().noneMatch(Repositories::looksLikeStorage)
                && !hasStorageImplementation(type.get());
        synchronized (PERSISTENCE_LOCK) {
            type.get().setData(OWN_NON_STORAGE, nonStorage);
        }
        return nonStorage;
    }

    private boolean looksLikeStorage(TypeDeclaration<?> type) {
        // DAO, в отличие от "репозитория", ничего другого не означает
        if (DAO_NAME.matcher(type.getNameAsString()).matches()) {
            return true;
        }
        boolean annotated = TestClasses.annotationNames(type).stream().anyMatch(STORAGE_ANNOTATIONS::contains)
                || type.getMethods().stream()
                .flatMap(method -> TestClasses.annotationNames(method).stream())
                .anyMatch(STORAGE_ANNOTATIONS::contains);
        boolean importsStorage = type.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream())
                .map(ImportDeclaration::getNameAsString)
                .anyMatch(name -> STORAGE_PACKAGES.stream().anyMatch(name::startsWith));
        boolean storageClient = type.getFields().stream()
                .map(field -> LocalTypes.typeName(field.getElementType()))
                .anyMatch(STORAGE_CLIENTS::contains);
        boolean queries = type.getMethods().stream()
                .anyMatch(method -> QUERY_METHOD.matcher(method.getNameAsString()).matches());
        return annotated || importsStorage || storageClient || queries;
    }

    /**
     * Интерфейс AdministrationDAO о базе ничего не говорит, а его реализация HibernateAdministrationDAO работает
     * с Hibernate; адаптер порта UserRepository отдает вызовы репозиторию Spring Data в своем поле.
     * Обертка того же типа (FilterRepository с полем Repository in) хранилищем от этого не становится
     */
    private boolean hasStorageImplementation(TypeDeclaration<?> type) {
        ProjectSubtypes subtypes = type.findCompilationUnit().map(ProjectSubtypes::of).orElse(null);
        if (subtypes == null) {
            return false;
        }
        Set<String> visited = new HashSet<>();
        Deque<String> names = new ArrayDeque<>(List.of(type.getNameAsString()));
        while (!names.isEmpty() && visited.size() < MAX_SUBTYPES) {
            String name = names.poll();
            if (!visited.add(name)) {
                continue;
            }
            for (TypeDeclaration<?> subtype : subtypes.directSubtypes(name)) {
                if (looksLikeStorage(subtype) || delegatesToStorage(subtype, visited)) {
                    return true;
                }
                names.add(subtype.getNameAsString());
            }
        }
        return false;
    }

    private boolean delegatesToStorage(TypeDeclaration<?> type, Set<String> wrapped) {
        return type.getFields().stream()
                .map(field -> LocalTypes.typeName(field.getElementType()))
                .filter(name -> !wrapped.contains(name) && !name.equals(type.getNameAsString()))
                .anyMatch(name -> DELEGATE.matcher(name).matches());
    }

    // RepositoryName repository: тип объявлен, импортирован явно и на репозиторий не похож - имя ничего не решает.
    // Неизвестный тип без импорта не в счет: о нем судим по имени
    private boolean isDeclaredAsOtherType(Expression scope) {
        Optional<String> declared = LocalTypes.findDeclaration(scope)
                .flatMap(LocalTypes::declaredType)
                .filter(type -> !REPOSITORY.matcher(type).matches());
        if (declared.isEmpty()) {
            return false;
        }
        String suffix = PACKAGE_SEPARATOR + declared.get();
        return scope.findCompilationUnit().map(TypeImports::of)
                .filter(imports -> imports.explicit().stream().anyMatch(name -> name.endsWith(suffix)))
                .isPresent();
    }

    // label.getRepository().getName() в Bazel - внешний репозиторий кода, а не таблица. Результат вызова
    // getRepository() считается репозиторием, только если файл вообще работает с хранилищем: JPA, Spring Data,
    // тип *Repository или *Dao, @Transactional
    private boolean isPersistenceFile(Expression scope) {
        Optional<CompilationUnit> unit = scope.findCompilationUnit();
        if (unit.isEmpty()) {
            return true;
        }
        synchronized (PERSISTENCE_LOCK) {
            if (unit.get().containsData(PERSISTENCE_CODE)) {
                return unit.get().getData(PERSISTENCE_CODE);
            }
        }
        boolean persistence = JpaEntities.isPersistenceCode(unit.get());
        synchronized (PERSISTENCE_LOCK) {
            unit.get().setData(PERSISTENCE_CODE, persistence);
        }
        return persistence;
    }

    // ClassOrInterfaceDeclaration repository: тип объявлен в коде и импортирован из библиотеки (не из пакетов
    // проекта), а по имени на репозиторий не похож - имя переменной тут ничего не говорит
    private boolean isLibraryType(Expression scope) {
        Optional<String> declared = LocalTypes.typeOf(scope);
        Optional<CompilationUnit> unit = scope.findCompilationUnit();
        if (declared.isEmpty() || unit.isEmpty() || REPOSITORY.matcher(declared.get()).matches()) {
            return false;
        }
        TypeImports imports = TypeImports.of(unit.get());
        String own = rootOf(imports.packageName());
        if (own.isEmpty()) {
            return false;
        }
        String suffix = PACKAGE_SEPARATOR + declared.get();
        for (String name : imports.explicit()) {
            if (name.endsWith(suffix) && !name.startsWith(own)) {
                return true;
            }
        }
        return false;
    }

    // ru.akvine.zond.rules -> ru.akvine. Точка в конце отделяет ru.akvine от ru.akvine2.
    private String rootOf(String packageName) {
        int first = packageName.indexOf('.');
        if (first < 0) {
            return "";
        }
        int second = packageName.indexOf('.', first + 1);
        return second < 0 ? packageName + PACKAGE_SEPARATOR : packageName.substring(0, second + 1);
    }
}
