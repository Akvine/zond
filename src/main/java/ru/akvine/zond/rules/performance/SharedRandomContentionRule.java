package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Общий генератор в интенсивном цикле. Задержки зависят от провайдера и уровня конкуренции.
 * У SecureRandom важно сохранить требования к непредсказуемости при любой оптимизации.
 */
@Component
public class SharedRandomContentionRule extends AbstractRule implements ProjectRule {
    private static final String SECURE_RANDOM = "SecureRandom";
    private static final Set<String> RANDOM_TYPES = Set.of(SECURE_RANDOM, "Random");
    private static final String SET_SEED = "setSeed";

    // Секрет обязан быть непредсказуемым: такой генератор менять на быстрый нельзя
    private static final Pattern SECRET_CONTEXT = Pattern.compile(
            "(?i)(token|password|passwd|secret|salt|nonce|otp|session|apikey|api_key|captcha|verification|crypt"
                    + "|cipher|signature|jwt|csrf|credential|keygen|privatekey|secretkey)");

    // Признаки того, что код проекта выполняется несколькими потоками сразу
    private static final Set<String> CONCURRENT_ANNOTATIONS = Set.of(
            "RestController", "Controller", "Async", "Scheduled", "RabbitListener", "KafkaListener", "JmsListener",
            "SqsListener", "MessageMapping");
    private static final Set<String> CONCURRENT_TYPES = Set.of(
            "ExecutorService", "Executor", "ThreadPoolTaskExecutor", "CompletableFuture", "ForkJoinPool", "Thread");
    private static final Set<String> CONCURRENT_CALLS = Set.of("parallelStream", "parallel");

    private record Candidate(SourceFile file, VariableDeclarator variable) {
    }

    @Override
    public String code() {
        return RuleCodes.SHARED_RANDOM_CONTENTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет общий на все потоки генератор случайных чисел (Random, SecureRandom),"
                + " созданный без seed и не связанный с секретами";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Candidate> candidates = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (FieldDeclaration field : sourceFile.nodesOf(FieldDeclaration.class)) {
                generators(field).forEach(variable -> candidates.add(new Candidate(sourceFile, variable)));
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        // Потоки ищутся по всему проекту - и только когда есть о чем сообщать
        boolean concurrent = isConcurrent(sourceFiles);
        return candidates.stream()
                .map(candidate -> violation(candidate.file(), candidate.variable(), message(candidate.variable()))
                        // SecureRandom без единого слова о секретах - скорее всего данные, но не наверняка
                        .withConfidence(concurrent && !isSecure(candidate.variable())
                                ? Confidence.PROBABLE
                                : Confidence.SUSPICION))
                .toList();
    }

    private List<VariableDeclarator> generators(FieldDeclaration field) {
        Optional<ClassOrInterfaceDeclaration> owner = field.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> isShared(field, type));
        if (owner.isEmpty() || TestClasses.isInside(field)) {
            return List.of();
        }
        return field.getVariables().stream()
                .filter(variable -> isUnseededGenerator(variable) && isHeavilyUsed(variable)
                        && !isSecret(owner.get(), variable))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    // Статическое поле и поле бина-одиночки - один экземпляр на все потоки
    private boolean isShared(FieldDeclaration field, ClassOrInterfaceDeclaration owner) {
        return field.isStatic() || SpringBeans.isBean(owner);
    }

    // new Random(), new SecureRandom(): seed не задан ни при создании, ни позже
    private boolean isUnseededGenerator(VariableDeclarator variable) {
        Optional<Expression> initializer = variable.getInitializer().map(Nodes::unwrap);
        boolean created = initializer.filter(Expression::isObjectCreationExpr)
                .map(Expression::asObjectCreationExpr)
                .filter(creation -> RANDOM_TYPES.contains(creation.getType().getNameAsString())
                        && creation.getArguments().isEmpty())
                .isPresent();
        return created && usages(variable).stream().noneMatch(usage -> usage.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr call && SET_SEED.equals(call.getNameAsString()))
                .isPresent());
    }

    private boolean isSecure(VariableDeclarator variable) {
        return variable.getInitializer()
                .filter(initializer -> initializer.toString().contains(SECURE_RANDOM))
                .isPresent();
    }

    // Одно число на запрос - не узкое место. Узким местом генератор становится, когда из него берут
    // значения в цикле либо отдают его другому коду, который делает это сам
    private boolean isHeavilyUsed(VariableDeclarator variable) {
        return usages(variable).stream().anyMatch(usage -> Loops.isRepeated(usage) || escapes(usage));
    }

    // Передан аргументом, присвоен или возвращен: дальше им пользуются уже другие
    private boolean escapes(NameExpr usage) {
        Node parent = usage.getParentNode().orElse(null);
        return !(parent instanceof MethodCallExpr call && call.getScope().filter(scope -> scope == usage).isPresent());
    }

    private List<NameExpr> usages(VariableDeclarator variable) {
        String name = variable.getNameAsString();
        return variable.findAncestor(ClassOrInterfaceDeclaration.class)
                .map(owner -> owner.findAll(NameExpr.class).stream()
                        .filter(usage -> usage.getNameAsString().equals(name))
                        .toList())
                .orElse(List.of());
    }

    // О назначении генератора говорят имена: самого поля, класса и методов, где им пользуются
    private boolean isSecret(ClassOrInterfaceDeclaration owner, VariableDeclarator variable) {
        if (SECRET_CONTEXT.matcher(variable.getNameAsString()).find()
                || SECRET_CONTEXT.matcher(owner.getNameAsString()).find()) {
            return true;
        }
        return usages(variable).stream()
                .map(usage -> usage.findAncestor(MethodDeclaration.class))
                .flatMap(Optional::stream)
                .anyMatch(method -> SECRET_CONTEXT.matcher(method.getNameAsString()).find());
    }

    private boolean isConcurrent(List<SourceFile> sourceFiles) {
        for (SourceFile sourceFile : sourceFiles) {
            boolean annotated = sourceFile.nodesOf(AnnotationExpr.class).stream()
                    .anyMatch(annotation -> CONCURRENT_ANNOTATIONS.contains(annotation.getNameAsString()));
            boolean typed = sourceFile.nodesOf(ClassOrInterfaceType.class).stream()
                    .anyMatch(type -> CONCURRENT_TYPES.contains(type.getNameAsString()));
            boolean parallel = sourceFile.nodesOf(MethodCallExpr.class).stream()
                    .anyMatch(call -> CONCURRENT_CALLS.contains(call.getNameAsString()));
            if (annotated || typed || parallel) {
                return true;
            }
        }
        return false;
    }

    private String message(VariableDeclarator variable) {
        String subject = "Общий генератор '" + variable.getNameAsString() + "'. ";
        if (isSecure(variable)) {
            return subject + "В зависимости от провайдера SecureRandom генерация может выполняться под общей блокировкой."
                    + " Проверьте конкуренцию потоков профилировщиком. Если важна непредсказуемость данных,"
                    + " сохраняйте SecureRandom при оптимизации.";
        }
        return subject + "При плотной параллельной генерации потоки могут конкурировать за состояние Random."
                + " Если воспроизводимость и непредсказуемость не требуются, рассмотрите ThreadLocalRandom.current()"
                + " или отдельный генератор L64X128MixRandom на задачу.";
    }
}
