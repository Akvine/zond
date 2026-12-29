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
import ru.akvine.zond.rules.support.BeanLocks;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ParallelPipelines;
import ru.akvine.zond.rules.support.SharedCollections;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.ThreadReach;

import java.util.ArrayList;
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

    public List<Violation> checkFile(SourceFile sourceFile, ThreadReach reach) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration bean : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            // @Scope("prototype"), @StepScope, @ServerEndpoint: у каждого потребителя свой экземпляр, но статическое
            // поле у них одно на всех - пул подключений WebSocket меняют все соединения сразу
            boolean singleton = BeanScopes.isSingletonBean(bean);
            if (!singleton && !(SpringBeans.isBean(bean) && BeanScopes.isShortLived(bean))) {
                continue;
            }
            ParallelPipelines streams = ParallelPipelines.of(sourceFile);
            BeanLocks instanceLocks = new BeanLocks(bean, streams, false);
            BeanLocks classLocks = new BeanLocks(bean, streams, true);
            for (FieldDeclaration field : bean.getFields()) {
                if (!singleton && !field.isStatic()) {
                    continue;
                }
                for (VariableDeclarator variable : field.getVariables()) {
                    if (!isNotThreadSafe(variable)) {
                        continue;
                    }
                    BeanLocks locks = field.isStatic() ? classLocks : instanceLocks;
                    List<BeanLocks.Access> accesses = accesses(bean, variable, locks, streams);
                    Set<String> writers = BeanLocks.unsafeWriters(accesses);
                    if (!writers.isEmpty()) {
                        boolean singleThread = accesses.stream()
                                .allMatch(access -> reach.of(access.method()) == ThreadReach.Reach.SINGLE);
                        Violation violation = violation(sourceFile, variable,
                                "Коллекция '" + variable.getNameAsString() + "' в бине '" + bean.getNameAsString()
                                        + "' не потокобезопасна, а меняется в методе " + String.join(", ", writers)
                                        + (singleton ? ": бин один на все потоки" : ": статическое поле одно на все экземпляры")
                                        + ". При записи и другом обращении нет общей защиты."
                                        + " Используйте общую блокировку или потокобезопасную коллекцию"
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
    public boolean isNotThreadSafe(VariableDeclarator variable) {
        String type = variable.getInitializer()
                .map(Nodes::unwrap)
                .filter(initializer -> initializer.isObjectCreationExpr())
                .map(initializer -> initializer.asObjectCreationExpr().getType().getNameAsString())
                .orElseGet(() -> LocalTypes.typeName(variable.getType()));
        return NOT_THREAD_SAFE_TYPES.contains(type);
    }

    public List<BeanLocks.Access> accesses(ClassOrInterfaceDeclaration bean, VariableDeclarator field,
                                           BeanLocks locks, ParallelPipelines streams) {
        List<BeanLocks.Access> accesses = new ArrayList<>();
        String name = field.getNameAsString();
        for (MethodDeclaration method : bean.getMethods()) {
            if (method.findFirst(SimpleName.class, item -> item.getIdentifier().equals(name)).isEmpty()) {
                continue;
            }
            boolean startup = Annotations.has(method, POST_CONSTRUCT) || CodeContexts.isStartupMethod(method)
                    || isCalledOnlyOnStartup(bean, method);
            for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                boolean algorithm = SharedCollections.algorithm(call);
                Expression expression = algorithm ? call.getArgument(0) : call.getScope().orElse(null);
                if (expression == null || SharedCollections.root(expression) != field
                        || !active(call, method, startup, streams)) {
                    continue;
                }
                boolean write = algorithm || SharedCollections.writes(call.getNameAsString());
                accesses.add(locks.access(method, call, write));
            }
            for (MethodReferenceExpr reference : method.findAll(MethodReferenceExpr.class)) {
                if (SharedCollections.root(reference) == field && active(reference, method, startup, streams)
                        && MethodReferences.elementOperation(reference).isPresent()) {
                    accesses.add(locks.access(method, reference, SharedCollections.writes(reference.getIdentifier())));
                }
            }
        }
        return accesses;
    }

    public boolean active(Node site, MethodDeclaration method, boolean startup, ParallelPipelines streams) {
        return (!startup || CodeContexts.isDeferred(site) || streams.enclosing(site).isPresent())
                && !streams.skipped(site) && !LazyPipeline.insideDormantCallback(site)
                && Nodes.enclosingCallable(site).orElse(null) == method && !ConstantValues.isUnreachable(site, method);
    }

    /**
     * Закрытый метод, который вызывают только при создании: из static-блока, конструктора или @PostConstruct.
     * {@code static { register(Kind.DATE, "date"); }} заполняет коллекцию до того, как ее увидит другой поток.
     */
    public boolean isCalledOnlyOnStartup(ClassOrInterfaceDeclaration bean, MethodDeclaration method) {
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

    public boolean isOnStartup(Node node) {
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
}
