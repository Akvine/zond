package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.ThreadReach;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Component
public class NonThreadSafeCollectionInBeanRule extends AbstractRule implements ProjectRule {
    // Гонки нет, пока метод вызывает один поток; находка остается подозрением на случай, если это изменится
    private static final String SINGLE_THREAD_NOTE = ". Сейчас все методы, которые обращаются к коллекции, выполняет"
            + " один поток (запуск, служебная операция или обработчик интерфейса): гонка появится, если к ней"
            + " обратятся из нескольких";
    private static final String POST_CONSTRUCT = "PostConstruct";

    private static final Set<String> NOT_THREAD_SAFE_TYPES = Set.of(
            "HashMap", "LinkedHashMap", "TreeMap", "ArrayList", "LinkedList", "HashSet", "LinkedHashSet", "TreeSet",
            "ArrayDeque", "PriorityQueue");

    private static final Set<String> MUTATING_METHODS = Set.of(
            "put", "putAll", "putIfAbsent", "computeIfAbsent", "compute", "merge", "add", "addAll", "remove",
            "removeAll", "removeIf", "clear", "push", "pop", "poll", "offer");

    @Override
    public String code() {
        return RuleCodes.NON_THREAD_SAFE_COLLECTION_IN_BEAN_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет в Spring-бинах обычные коллекции (HashMap, ArrayList), которые меняются в методах";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ThreadReach reach = ThreadReach.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            violations.addAll(checkFile(sourceFile, reach));
        }
        return violations;
    }

    private List<Violation> checkFile(SourceFile sourceFile, ThreadReach reach) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration bean : sourceFile.findAll(ClassOrInterfaceDeclaration.class)) {
            // @Scope("prototype"), @StepScope, @ServerEndpoint: у каждого потребителя свой экземпляр, но статическое
            // поле у них одно на всех - пул подключений WebSocket меняют все соединения сразу
            boolean singleton = BeanScopes.isSingletonBean(bean);
            if (!singleton && !(SpringBeans.isBean(bean) && BeanScopes.isShortLived(bean))) {
                continue;
            }
            for (FieldDeclaration field : bean.getFields()) {
                if (!singleton && !field.isStatic()) {
                    continue;
                }
                for (VariableDeclarator variable : field.getVariables()) {
                    if (!isNotThreadSafe(variable)) {
                        continue;
                    }
                    Set<String> writers = findWriters(bean, variable.getNameAsString());
                    if (!writers.isEmpty()) {
                        // Коллекцию портит и чтение во время записи, поэтому один поток должен выполнять все
                        // методы, которые к ней обращаются, а не только пишущие
                        String collection = variable.getNameAsString();
                        List<MethodDeclaration> methods = bean.getMethods().stream()
                                .filter(method -> method.findAll(SimpleName.class).stream()
                                        .anyMatch(name -> name.getIdentifier().equals(collection)))
                                .toList();
                        if (field.isPrivate() && !field.isStatic() && guardedByBean(bean, methods, collection)) {
                            continue;
                        }
                        boolean singleThread = !methods.isEmpty()
                                && methods.stream().allMatch(method -> reach.of(method) == ThreadReach.Reach.SINGLE);
                        Violation violation = violation(sourceFile, variable,
                                "Коллекция '" + variable.getNameAsString() + "' в бине '" + bean.getNameAsString()
                                        + "' не потокобезопасна, а меняется в методе " + String.join(", ", writers)
                                        + (singleton ? ": бин один на все потоки" : ": статическое поле одно на все экземпляры")
                                        + ", одновременная запись портит коллекцию вплоть до"
                                        + " зависания HashMap; используйте ConcurrentHashMap / CopyOnWriteArrayList"
                                        + (singleThread ? SINGLE_THREAD_NOTE : ""));
                        violations.add(singleThread ? violation.withConfidence(Confidence.SUSPICION) : violation);
                    }
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }

    // По инициализатору (Map<K, V> cache = new HashMap<>()) либо по объявленному типу
    private boolean isNotThreadSafe(VariableDeclarator variable) {
        String type = variable.getInitializer()
                .map(Nodes::unwrap)
                .filter(initializer -> initializer.isObjectCreationExpr())
                .map(initializer -> initializer.asObjectCreationExpr().getType().getNameAsString())
                .orElseGet(() -> LocalTypes.typeName(variable.getType()));
        return NOT_THREAD_SAFE_TYPES.contains(type);
    }

    // Методы, которые меняют коллекцию без синхронизации. @PostConstruct выполняется один раз до начала работы
    private Set<String> findWriters(ClassOrInterfaceDeclaration bean, String collection) {
        Set<String> writers = new LinkedHashSet<>();
        for (MethodDeclaration method : bean.getMethods()) {
            if (Annotations.has(method, POST_CONSTRUCT) || CodeContexts.isStartupMethod(method)
                    || isCalledOnlyOnStartup(bean, method)) {
                continue;
            }
            boolean writes = method.findAll(MethodCallExpr.class).stream()
                    .filter(call -> MUTATING_METHODS.contains(call.getNameAsString()))
                    .filter(call -> call.getScope().filter(scope -> isOwnCollection(scope, collection)).isPresent())
                    .anyMatch(call -> CodeContexts.isDeferred(call) || !method.isSynchronized()
                            && !isInsideSynchronized(call, method) && !CodeContexts.isUnderExplicitLock(call));
            if (writes) {
                writers.add("'" + method.getNameAsString() + "'");
            }
        }
        return writers;
    }

    // Монитор synchronized-метода удерживается и в его приватных помощниках. Проверяем все пути
    // к чтениям и записям. У рекурсивных помощников точка входа под монитором может быть общей.
    private boolean guardedByBean(ClassOrInterfaceDeclaration bean, List<MethodDeclaration> methods, String field) {
        if (bean.getMethods().stream().noneMatch(MethodDeclaration::isSynchronized)
                || methods.stream().flatMap(method -> method.findAll(SimpleName.class).stream())
                .anyMatch(name -> field.equals(name.getIdentifier()) && CodeContexts.isDeferred(name))) {
            return false;
        }
        List<MethodCallExpr> calls = bean.findAll(MethodCallExpr.class);
        List<MethodReferenceExpr> references = bean.findAll(MethodReferenceExpr.class);
        Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<MethodDeclaration> pending = new ArrayDeque<>(methods);
        boolean locked = false;
        while (!pending.isEmpty()) {
            MethodDeclaration method = pending.removeFirst();
            if (!seen.add(method)) {
                continue;
            }
            if (method.isSynchronized() && !method.isStatic()) {
                locked = true;
                continue;
            }
            if (!method.isPrivate() || method.isStatic() || CodeContexts.isCalledByFramework(method)
                    || references.stream().anyMatch(ref -> ref.getIdentifier().equals(method.getNameAsString()))) {
                return false;
            }
            boolean called = false;
            for (MethodCallExpr site : calls) {
                if (!MethodCalls.matches(method, site)) {
                    continue;
                }
                if (site.getScope().map(Nodes::unwrap).filter(scope -> !scope.isThisExpr()).isPresent()
                        || CodeContexts.isDeferred(site)
                        || !(Nodes.enclosingCallable(site).orElse(null) instanceof MethodDeclaration caller)
                        || caller.getParentNode().orElse(null) != bean) {
                    return false;
                }
                called = true;
                pending.addLast(caller);
            }
            if (!called) {
                return false;
            }
        }
        return locked;
    }

    /**
     * Закрытый метод, который вызывают только при создании: из static-блока, конструктора или @PostConstruct.
     * {@code static { register(Kind.DATE, "date"); }} заполняет коллекцию до того, как ее увидит другой поток.
     */
    private boolean isCalledOnlyOnStartup(ClassOrInterfaceDeclaration bean, MethodDeclaration method) {
        if (!method.isPrivate()) {
            return false;
        }
        List<MethodCallExpr> calls = bean.findAll(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals(method.getNameAsString()))
                .filter(call -> call.getScope().isEmpty() || call.getScope().get().isThisExpr()
                        || call.getScope().get().toString().equals(bean.getNameAsString()))
                .toList();
        return !calls.isEmpty() && calls.stream().allMatch(this::isOnStartup);
    }

    private boolean isOnStartup(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof InitializerDeclaration || current instanceof ConstructorDeclaration) {
                return true;
            }
            if (current instanceof MethodDeclaration method) {
                return Annotations.has(method, POST_CONSTRUCT) || CodeContexts.isStartupMethod(method);
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    // common.put(...) или this.common.put(...), а не settings.common.put(...) у только что созданного объекта
    private boolean isOwnCollection(Expression scope, String collection) {
        if (scope.isFieldAccessExpr()) {
            return scope.asFieldAccessExpr().getScope().isThisExpr()
                    && scope.asFieldAccessExpr().getNameAsString().equals(collection);
        }
        return scope.isNameExpr() && scope.asNameExpr().getNameAsString().equals(collection)
                && LocalTypes.findDeclaration(scope).filter(declaration -> declaration instanceof VariableDeclarator
                && declaration.getParentNode().filter(parent -> parent instanceof FieldDeclaration).isPresent())
                .isPresent();
    }

    private boolean isInsideSynchronized(Node node, MethodDeclaration method) {
        Node current = node.getParentNode().orElse(null);
        while (current != null && current != method) {
            if (current instanceof SynchronizedStmt) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }
}
