package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AttemptResults;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestDoubles;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class IgnoredBooleanResultRule extends AbstractRule implements ProjectRule {
    private static final String FILE = "File";

    // Методы File сообщают о неудаче не исключением, а значением false
    private static final Set<String> FILE_METHODS = Set.of(
            "delete", "mkdir", "mkdirs", "createNewFile", "renameTo", "setReadable", "setWritable",
            "setExecutable", "setLastModified");

    // Попытка, которая может не удаться: без проверки результата код продолжит работу как после успеха
    private static final Set<String> ATTEMPT_METHODS = Set.of("tryLock", "tryAcquire", "awaitTermination");

    private static final String OFFER = "offer";
    private static final Set<String> QUEUE_SUFFIXES = Set.of("Queue", "Deque");
    private static final Set<String> UNBOUNDED_QUEUES = Set.of(
            "PriorityQueue", "ArrayDeque", "LinkedList", "ConcurrentLinkedQueue", "ConcurrentLinkedDeque",
            "PriorityBlockingQueue", "DelayQueue", "LinkedTransferQueue");
    private static final Set<String> OPTIONALLY_BOUNDED_QUEUES = Set.of("LinkedBlockingQueue", "LinkedBlockingDeque");
    private static final String BLOCKING = "Blocking";

    @Override
    public String code() {
        return RuleCodes.IGNORED_BOOLEAN_RESULT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет вызовы, которые сообщают о неудаче значением false, а результат не проверяется";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        return files.stream().flatMap(file -> checkFile(files, file).stream()).toList();
    }

    private List<Violation> checkFile(List<SourceFile> files, SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ExpressionStmt statement : sourceFile.nodesOf(ExpressionStmt.class)) {
            // Тело лямбды-выражения хранится как оператор, но его результат возвращается
            boolean isLambdaBody = statement.getParentNode().filter(parent -> parent instanceof LambdaExpr).isPresent();
            if (isLambdaBody || !statement.getExpression().isMethodCallExpr()) {
                continue;
            }

            MethodCallExpr call = statement.getExpression().asMethodCallExpr();
            if (ATTEMPT_METHODS.contains(call.getNameAsString()) && call.getScope().isPresent()) {
                checkAttempt(files, sourceFile, call).ifPresent(violations::add);
            } else {
                describeProblem(call).filter(problem -> !TestDoubles.simulated(call))
                        .ifPresent(problem -> violations.add(violation(sourceFile, call,
                                "Результат '" + call + "' не проверяется. " + problem)));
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
        return ErrorType.LOGICAL;
    }

    private Optional<Violation> checkAttempt(List<SourceFile> files, SourceFile file, MethodCallExpr call) {
        if (TestDoubles.simulated(call) || AttemptResults.verifiesDelegation(call)) {
            return Optional.empty();
        }
        return switch (AttemptResults.contract(files, call)) {
            case NO_FAILURE_RESULT -> Optional.empty();
            case DEPENDS_ON_IMPLEMENTATION -> Optional.of(violation(file, call, "Результат '" + call
                    + "' отброшен. Часть реализаций всегда возвращает true при нормальном завершении."
                    + " Проверьте контракт выбранной реализации при её замене.").withConfidence(Confidence.SUSPICION));
            case MAY_FAIL -> Optional.of(violation(file, call, "Результат '" + call
                    + "' не проверяется. Если метод возвращает false, проверьте, допустимо ли продолжать работу."));
        };
    }

    private Optional<String> describeProblem(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return Optional.empty();
        }

        Expression scope = call.getScope().get();
        String method = call.getNameAsString();
        Optional<String> type = LocalTypes.typeOf(scope);

        if (FILE_METHODS.contains(method) && type.filter(FILE::equals).isPresent()) {
            if (method.equals("createNewFile")) {
                return Optional.of("createNewFile возвращает false, если файл уже существует."
                        + " Если требуется новый файл, защитите существующий от перезаписи.");
            }
            return Optional.of("Значение false может указывать на невыполненную файловую операцию."
                    + " Проверьте результат или используйте соответствующий метод Files.");
        }
        if (OFFER.equals(method) && type.filter(this::isQueue).isPresent() && mayBeFull(scope, type.get())) {
            return Optional.of("Если очередь заполнена, элемент не добавится. Проверьте результат"
                    + " либо используйте put / add");
        }
        return Optional.empty();
    }

    /**
     * offer возвращает false только у очереди с пределом размера. PriorityQueue, ArrayDeque, LinkedList,
     * ConcurrentLinkedQueue и LinkedBlockingQueue без емкости растут, пока есть память: элемент в них не теряется.
     * Очередь, о которой известен только интерфейс Queue или Deque, пределом не считается; BlockingQueue - считается
     */
    private boolean mayBeFull(Expression queue, String declaredType) {
        Optional<ObjectCreationExpr> created = LocalTypes.findInitializer(queue)
                .map(Nodes::unwrap)
                .filter(Expression::isObjectCreationExpr)
                .map(Expression::asObjectCreationExpr);
        if (created.isPresent()) {
            String createdType = created.get().getType().getNameAsString();
            if (UNBOUNDED_QUEUES.contains(createdType)) {
                return false;
            }
            // new LinkedBlockingQueue<>() без емкости - без предела, new LinkedBlockingQueue<>(100) - с пределом
            if (OPTIONALLY_BOUNDED_QUEUES.contains(createdType)) {
                return !created.get().getArguments().isEmpty();
            }
            return true;
        }
        return !UNBOUNDED_QUEUES.contains(declaredType) && declaredType.contains(BLOCKING);
    }

    private boolean isQueue(String type) {
        return QUEUE_SUFFIXES.stream().anyMatch(type::endsWith);
    }
}
