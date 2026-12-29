package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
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
import ru.akvine.zond.rules.files.LombokEqualitySettings.Settings;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EqualityComparisons;
import ru.akvine.zond.rules.support.EqualityContracts;
import ru.akvine.zond.rules.support.EqualityState;
import ru.akvine.zond.rules.support.GeneratedEquality;
import ru.akvine.zond.rules.support.LombokAccessors;
import ru.akvine.zond.rules.support.LombokEntityMethods;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.privacy.CredentialValues;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Проверяет симметрию ручного equals и потерю полей, участвующих в сравнении предка. */
@Component
public class EqualsInstanceofInHierarchyRule extends AbstractRule implements ProjectRule, ContextRule {
    private static final RuleParameter INCLUDE_TRACE = new RuleParameter("include-trace-metadata", 0,
            "1 включает замечания о сгенерированных идентификаторах трассировки без найденных сравнений");

    private static final Settings DEFAULTS = new Settings(Mode.WARN, false, false);
    private static final int MAX_ANCESTORS = 32;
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
        Map<SourceFile, Settings> cache = new IdentityHashMap<>();
        return checkProject(context.sources(), file -> cache.computeIfAbsent(file,
                current -> settings.resolve(current.path())));
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        return checkProject(sourceFiles, file -> DEFAULTS);
    }

    public List<Violation> checkProject(List<SourceFile> sourceFiles, Function<SourceFile, Settings> settings) {
        boolean includeTrace = value(INCLUDE_TRACE) > 0;
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        Set<String> candidates = new HashSet<>();
        List<Pending> pending = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (type.getExtendedTypes().isEmpty() || type.isInterface() || Annotations.hasAny(type, STORED)) {
                    continue;
                }
                ClassOrInterfaceDeclaration parent = equalityOwner(type, classes);
                if (parent == null || parent.isAbstract() && (kindOf(type) != Kind.LOMBOK || kindOf(parent) != Kind.LOMBOK)) {
                    continue;
                }
                Optional<Problem> problem = describe(type, parent, settings.apply(sourceFile).mode(), classes, settings);
                if (problem.isPresent()) {
                    candidates.add(type.getNameAsString());
                    boolean traceOnly = !includeTrace && problem.get().generated() && kindOf(type) == Kind.LOMBOK
                            && kindOf(parent) == Kind.LOMBOK && EqualityState.onlyGeneratedTrace(parent, type);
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

    /** Промежуточный класс без переопределения сохраняет контракт ближайшего предка. */
    public ClassOrInterfaceDeclaration equalityOwner(ClassOrInterfaceDeclaration child, ProjectClasses classes) {
        ClassOrInterfaceDeclaration current = child;
        for (int step = 0; step < MAX_ANCESTORS; step++) {
            current = classes.parent(current).orElse(null);
            if (current == null || current == child || Annotations.hasAny(current, STORED)) {
                return null;
            }
            if (kindOf(current) != Kind.NONE) {
                return current;
            }
            if (EqualityContracts.objectEquals(current).isPresent()) {
                return null;
            }
        }
        return null;
    }

    public record InheritedState(Optional<String> difference, boolean sensitive) {
    }

    /** Проверяем всю цепочку callSuper, даже если первое различающееся поле найдено раньше. */
    public InheritedState inheritedState(ClassOrInterfaceDeclaration parent, ClassOrInterfaceDeclaration child,
                                         ProjectClasses classes, Function<SourceFile, Settings> options) {
        ClassOrInterfaceDeclaration current = parent;
        Optional<String> difference = Optional.empty();
        boolean sensitive = false;
        for (int depth = 0; depth < MAX_ANCESTORS && current != null; depth++) {
            if (kindOf(current) != Kind.LOMBOK) {
                if (difference.isEmpty()) {
                    difference = EqualityState.firstDifference(current);
                }
                sensitive |= current.getFields().stream().flatMap(field -> field.getVariables().stream())
                        .anyMatch(variable -> CredentialValues.secretKey(variable.getNameAsString()));
                break;
            }
            SourceFile source = classes.fileOf(current);
            Settings settings = source == null ? DEFAULTS : options.apply(source);
            if (difference.isEmpty()) {
                difference = GeneratedEquality.difference(current, child, Boolean.TRUE.equals(settings.direct()));
            }
            sensitive |= LombokEntityMethods.directFields(current, LombokEntityMethods.EQUALITY)
                    .stream().anyMatch(CredentialValues::secretKey);
            if (!GeneratedEquality.option(current, CALL_SUPER).orElse(settings.mode() == Mode.CALL)) {
                break;
            }
            current = equalityOwner(current, classes);
        }
        return new InheritedState(difference, sensitive);
    }

    public Optional<Problem> describe(ClassOrInterfaceDeclaration type, ClassOrInterfaceDeclaration parent,
                                      Mode mode, ProjectClasses classes, Function<SourceFile, Settings> settings) {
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
            if (EqualityContracts.checksCanEqual(parent, type, own == Kind.LOMBOK)) {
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
        if (own == Kind.LOMBOK && mode != Mode.CALL && !decidesOnSuper(type, "EqualsAndHashCode")) {
            InheritedState state = inheritedState(parent, type, classes, settings);
            if (inherited == Kind.LOMBOK && state.difference().isEmpty()) {
                return Optional.empty();
            }
            if (mode == Mode.UNKNOWN) {
                return Optional.of(new Problem("Не удалось определить параметр callSuper в lombok.config для '"
                        + child + "'. Без вызова super.equals не учитываются поля предка '" + ancestor + "'",
                        Confidence.SUSPICION, true));
            }
            String explanation = decidesOnSuper(type, "ToString")
                    ? " Параметр callSuper у @ToString влияет только на текстовое представление." : "";
            String difference = state.difference()
                    .map(field -> " Например, может различаться '" + field + "'.").orElse("");
            String advice = state.sensitive()
                    ? " Не включайте секреты в ключ сравнения. Укажите явно, какие бизнес-поля определяют равенство"
                    : " Если различие существенно, рассмотрите @EqualsAndHashCode(callSuper = true)";
            return Optional.of(new Problem("В equals и hashCode класса '" + child
                    + "' не учитываются поля предка '" + ancestor + "'." + difference + explanation + advice,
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
        if (EqualityContracts.strictClass(explicit.get(), type)) {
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
