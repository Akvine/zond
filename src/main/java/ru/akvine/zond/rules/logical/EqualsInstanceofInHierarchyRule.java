package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.LombokEqualitySettings;
import ru.akvine.zond.rules.files.LombokEqualitySettings.Mode;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EqualityComparisons;
import ru.akvine.zond.rules.support.EqualityContracts;
import ru.akvine.zond.rules.support.EqualityState;
import ru.akvine.zond.rules.support.LombokAccessors;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Наследник класса-значения с новым полем. Расширить класс, у которого есть equals, и добавить поле, не нарушив
 * договор equals, нельзя: либо сравнение перестает быть симметричным, либо новое поле в нем не участвует.
 * Поэтому классы-значения объявляют final, а новые данные добавляют композицией.
 */
@Component
public class EqualsInstanceofInHierarchyRule extends AbstractRule implements ProjectRule, ContextRule {
    private static final RuleParameter INCLUDE_TRACE = new RuleParameter("include-trace-metadata", 0,
            "1 включает замечания о сгенерированных идентификаторах трассировки без найденных сравнений");

    private static final String GET_CLASS = "getClass";
    private static final String CALL_SUPER = "callSuper";

    // Lombok сам пишет equals и hashCode по полям класса
    private static final Set<String> LOMBOK_EQUALS = Set.of("Data", "Value", "EqualsAndHashCode");
    // Хранимые объекты сравнивают по идентификатору, а не по всем полям: наследник с новым полем им не мешает
    private static final Set<String> STORED = Set.of("Entity", "MappedSuperclass", "Embeddable", "Document", "Table");
    private static final String NOT_COMPARED = ". Прямое использование сравнения в проекте не найдено."
            + " Если такие объекты не сравнивают и не используют как ключи, изменение может не требоваться";
    private static final String COMPOSITION = ". Для независимых типов можно объявить базовый класс final"
            + " и заменить наследование композицией";

    // Как класс сравнивает объекты
    public enum Kind {
        /** Своего equals нет */
        NONE,
        /** Тип проверяется через instanceof: наследник проходит проверку предка */
        INSTANCEOF,
        /** Тип проверяется через getClass(): равны только объекты одного класса */
        GET_CLASS,
        /** equals написан Lombok: он сверяет тип с обеих сторон через canEqual */
        LOMBOK
    }

    @Override
    public List<RuleParameter> parameters() {
        return List.of(INCLUDE_TRACE);
    }

    @Override
    public String code() {
        return RuleCodes.EQUALS_INSTANCEOF_IN_HIERARCHY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет наследников классов-значений с новыми полями: equals перестает быть"
                + " симметричным либо новые поля в сравнении не участвуют";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkProject(List.of(sourceFile));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        LombokEqualitySettings settings = new LombokEqualitySettings(context);
        return checkProject(context.sources(), file -> settings.forSource(file.path()));
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        return checkProject(sourceFiles, file -> Mode.WARN);
    }

    private List<Violation> checkProject(List<SourceFile> sourceFiles, Function<SourceFile, Mode> settings) {
        boolean includeTrace = value(INCLUDE_TRACE) > 0;
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        Set<String> candidates = new HashSet<>();
        List<Pending> pending = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
                Optional<ClassOrInterfaceDeclaration> parent = classes.parent(type);
                // У абстрактного предка своих объектов нет: сравнивать наследника не с кем
                if (parent.isEmpty() || parent.get().isAbstract() || parent.get().isInterface()
                        || Annotations.hasAny(type, STORED) || Annotations.hasAny(parent.get(), STORED)) {
                    continue;
                }
                Optional<Problem> problem = describe(type, parent.get(), settings.apply(sourceFile));
                if (problem.isPresent()) {
                    candidates.add(type.getNameAsString());
                    boolean traceOnly = !includeTrace && problem.get().generated() && kindOf(type) == Kind.LOMBOK
                            && kindOf(parent.get()) == Kind.LOMBOK && EqualityState.onlyGeneratedTrace(parent.get(), type);
                    pending.add(new Pending(sourceFile, type, problem.get(), traceOnly));
                }
            }
        }
        EqualityComparisons compared = new EqualityComparisons(classes, candidates);
        compared.index(sourceFiles);
        List<Violation> violations = new ArrayList<>(pending.size());
        for (Pending finding : pending) {
            ClassOrInterfaceDeclaration type = finding.type();
            Node place = EqualityContracts.objectEquals(type).map(method -> (Node) method).orElse(type.getName());
            Violation.Step use = compared.firstUse(type);
            if (use != null || !finding.traceOnly()) {
                violations.add(report(finding.source(), place, finding.problem(), use));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    /**
     * @param generated equals написан не руками: достался от предка либо от Lombok
     */
    public record Problem(String text, Confidence confidence, boolean generated) {
    }

    public record Pending(SourceFile source, ClassOrInterfaceDeclaration type, Problem problem, boolean traceOnly) {
    }

    /**
     * Объекты запросов и ответов обычно никто не сравнивает: equals у них есть только потому, что его дал
     * Lombok или предок. Пока класс в проекте не сравнивают и не кладут в Set и ключи Map, ошибка в таком
     * equals ни на что не влияет - это замечание, а не дефект
     */
    private Violation report(SourceFile sourceFile, Node place, Problem problem, Violation.Step use) {
        Violation issue = violation(sourceFile, place, problem.text() + COMPOSITION).withConfidence(problem.confidence());
        if (use != null && explainPaths()) {
            Violation.Step origin = new Violation.Step(sourceFile.path(), issue.line(),
                    "Сравнение в иерархии требует проверки", 0);
            return issue.withSteps(List.of(origin, use));
        }
        if (!problem.generated() || use != null) {
            return issue;
        }
        Confidence confidence = problem.confidence() == Confidence.CONFIRMED ? Confidence.SUSPICION : problem.confidence();
        return violation(sourceFile, place, problem.text() + COMPOSITION + NOT_COMPARED)
                .withConfidence(confidence).withLevel(ErrorLevel.INFO);
    }

    private Optional<Problem> describe(ClassOrInterfaceDeclaration type, ClassOrInterfaceDeclaration parent, Mode mode) {
        Kind inherited = kindOf(parent);
        Kind own = kindOf(type);
        String child = type.getNameAsString();
        String ancestor = parent.getNameAsString();
        boolean closed = EqualityContracts.objectEquals(parent).filter(MethodDeclaration::isFinal).isPresent();
        if (inherited == Kind.NONE || closed) {
            return Optional.empty();
        }

        if (own == Kind.NONE) {
            // Свой equals есть, но тип он не сверяет - как он сравнивает, по коду не понять
            Optional<String> added = EqualityState.firstDifference(type);
            if (added.isEmpty() || EqualityContracts.objectEquals(type).isPresent()) {
                return Optional.empty();
            }
            String methods = type.getMethodsByName("hashCode").stream().anyMatch(method -> method.getParameters().isEmpty())
                    ? "equals" : "equals и hashCode";
            return Optional.of(new Problem("Класс '" + child + "' наследует класс-значение '" + ancestor
                    + "' и добавляет поле '" + added.get() + "'. Методы сравнения (" + methods
                    + ") остаются от предка. Новое поле не участвует в сравнении. "
                    + "При одинаковых остальных данных коллекция может считать объекты равными",
                    Confidence.PROBABLE, true));
        }
        if (inherited == Kind.LOMBOK && (own == Kind.INSTANCEOF || own == Kind.GET_CLASS)
                && !EqualityContracts.overridesCanEqual(type)) {
            return Optional.of(new Problem("Класс '" + child + "' сужает сравнение по типу, а у '"
                    + ancestor + "' Lombok проверяет canEqual. Если поля родителя совпадут, объекты могут"
                    + " сравниваться несимметрично. Проверьте canEqual в наследнике", Confidence.PROBABLE, false));
        }
        if (inherited == Kind.INSTANCEOF) {
            if (EqualityContracts.checksCanEqual(parent, type)) {
                return Optional.empty();
            }
            String how = own == Kind.INSTANCEOF
                    ? "equals у '" + child + "' и у предка '" + ancestor + "' сверяют тип через instanceof,"
                    + " а наследник сравнивает еще и свои поля"
                    : "equals у предка '" + ancestor + "' сверяет тип через instanceof и принимает наследника,"
                    + " а equals у '" + child + "' предка не принимает";
            return Optional.of(new Problem(how + ". Возможен случай, когда предок.equals(наследник) вернет true,"
                    + " а наследник.equals(предок) вернет false. Сравнение перестает быть симметричным",
                    Confidence.PROBABLE, false));
        }
        if (own == Kind.LOMBOK && mode != Mode.CALL && !decidesOnSuper(type, "EqualsAndHashCode")
                && !(inherited == Kind.LOMBOK && EqualityState.fixedLombokParent(parent, type))) {
            if (mode == Mode.UNKNOWN) {
                return Optional.of(new Problem("Не удалось определить параметр callSuper в lombok.config для '"
                        + child + "'. Без вызова super.equals не учитываются поля предка '" + ancestor + "'",
                        Confidence.SUSPICION, true));
            }
            String explanation = decidesOnSuper(type, "ToString")
                    ? " Параметр callSuper у @ToString влияет только на текстовое представление." : "";
            String difference = EqualityState.firstDifference(parent)
                    .map(field -> " Например, может различаться '" + field + "'.").orElse("");
            return Optional.of(new Problem("В equals и hashCode класса '" + child
                    + "' не учитываются поля предка '" + ancestor + "'." + difference + explanation
                    + " Если различие существенно, рассмотрите @EqualsAndHashCode(callSuper = true)",
                    Confidence.CONFIRMED, true));
        }
        return Optional.empty();
    }

    private Kind kindOf(ClassOrInterfaceDeclaration type) {
        Optional<MethodDeclaration> explicit = EqualityContracts.objectEquals(type);
        if (explicit.isEmpty()) {
            boolean generated = LOMBOK_EQUALS.stream().anyMatch(name -> LombokAccessors.has(type, name))
                    && !EqualityContracts.blocksGeneration(type);
            return generated ? Kind.LOMBOK : Kind.NONE;
        }
        boolean byClass = explicit.get().findAll(MethodCallExpr.class).stream()
                .anyMatch(call -> GET_CLASS.equals(call.getNameAsString()));
        if (byClass) {
            return Kind.GET_CLASS;
        }
        // equals, который только передает сравнение дальше, сам тип не сверяет: судить о нем нельзя
        return EqualityContracts.testsOwnType(explicit.get(), type) ? Kind.INSTANCEOF : Kind.NONE;
    }

    // @EqualsAndHashCode(callSuper = ...): участвуют ли поля предка, решено явно - и true, и false здесь осознанный выбор
    private boolean decidesOnSuper(ClassOrInterfaceDeclaration type, String annotationName) {
        return LombokAccessors.has(type, annotationName) && type.getAnnotations().stream()
                .filter(annotation -> annotation.getName().getIdentifier().equals(annotationName))
                .filter(AnnotationExpr::isNormalAnnotationExpr)
                .flatMap(annotation -> annotation.asNormalAnnotationExpr().getPairs().stream())
                .anyMatch(pair -> CALL_SUPER.equals(pair.getNameAsString()));
    }
}
