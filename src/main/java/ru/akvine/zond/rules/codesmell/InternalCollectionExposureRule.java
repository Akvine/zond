package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Lombok;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class InternalCollectionExposureRule extends AbstractRule implements ProjectRule {
    private static final Set<String> MUTABLE_TYPES = Set.of(
            "List", "Set", "Map", "Collection", "ArrayList", "LinkedList", "HashSet", "HashMap", "TreeMap", "Date");

    // Сущностям и классам с данными (DTO) отдавать коллекцию как есть положено по их назначению
    private static final Set<String> DATA_CLASS_ANNOTATIONS =
            Set.of("Entity", "Embeddable", "MappedSuperclass", "Data", "Value", "Getter", "ConfigurationProperties");

    // У бина-одиночки геттеры Lombok данными его не делают: под запретом остаются только хранимые классы и настройки
    private static final Set<String> STORED_CLASS_ANNOTATIONS =
            Set.of("Entity", "Embeddable", "MappedSuperclass", "ConfigurationProperties");
    private static final Set<String> LOMBOK_GETTERS = Set.of("Getter", "Data", "Value");
    private static final String GETTER = "Getter";
    // @Getter(AccessLevel.NONE) и @Getter(AccessLevel.PRIVATE) наружу поле не отдают
    private static final Set<String> HIDDEN_ACCESS = Set.of("NONE", "PRIVATE");
    private static final String SHARED = " Бин один на все приложение: изменение увидят все запросы и потоки сразу";

    private static final Set<String> COPY_CONSTRUCTORS = Set.of("HashMap", "LinkedHashMap", "TreeMap", "ArrayList",
            "LinkedList", "HashSet", "LinkedHashSet", "TreeSet");
    private static final Set<String> READ_ONLY_COLLECTIONS = Set.of("emptyList", "emptySet", "emptyMap",
            "unmodifiableList", "unmodifiableSet", "unmodifiableMap", "unmodifiableCollection", "singleton",
            "singletonList", "singletonMap", "unmodifiableSortedSet", "unmodifiableSortedMap");

    @Override
    public String code() {
        return RuleCodes.INTERNAL_COLLECTION_EXPOSURE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет геттеры, которые отдают наружу внутреннюю изменяемую коллекцию или массив,"
                + " в том числе геттеры Lombok у бинов-одиночек";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        ProjectClasses classes = ProjectClasses.of(files);
        return files.stream().flatMap(file -> checkFile(file, classes).stream()).toList();
    }

    private List<Violation> checkFile(SourceFile sourceFile, ProjectClasses classes) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            boolean singleton = BeanScopes.isSingletonBean(type);
            if (type.isInterface() || Annotations.hasAny(type, singleton ? STORED_CLASS_ANNOTATIONS : DATA_CLASS_ANNOTATIONS)) {
                continue;
            }
            if (singleton) {
                reportLombokGetters(sourceFile, type, violations);
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (method.isPrivate() || method.isStatic() || !method.getParameters().isEmpty()) {
                    continue;
                }
                findReturnedField(method)
                        .flatMap(field -> LocalTypes.findField(method, field))
                        .filter(this::isMutable)
                        // У поля есть сеттер: класс - носитель данных, и его состояние и так меняют снаружи
                        .filter(field -> !hasSetter(type, field.getNameAsString()))
                        .filter(field -> !copiedByTestConsumer(sourceFile, type, method, classes))
                        .ifPresent(field -> violations.add(violation(sourceFile, method,
                                "Метод '" + method.getNameAsString() + "' возвращает ссылку на поле '"
                                        + field.getNameAsString() + "'. " + advice(field) + (singleton ? SHARED : ""))));
            }
        }
        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    // @Getter над полем или над классом бина: метода в коде нет, но коллекцию он отдает точно так же
    private void reportLombokGetters(SourceFile sourceFile, ClassOrInterfaceDeclaration type, List<Violation> violations) {
        boolean onClass = Annotations.hasAny(type, LOMBOK_GETTERS);
        for (FieldDeclaration field : type.getFields()) {
            if (field.isStatic() || isHidden(field) || !(onClass || Annotations.has(field, GETTER))) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                String name = variable.getNameAsString();
                String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
                // Геттер написан руками - Lombok свой не создаст, а написанный проверен выше
                if (!isMutable(variable) || hasSetter(type, name) || Lombok.hasSetter(type, field)
                        || !type.getMethodsByName(getter).isEmpty()) {
                    continue;
                }
                violations.add(violation(sourceFile, variable,
                        "Геттер Lombok отдает внутреннее поле '" + name + "' бина '" + type.getNameAsString()
                                + "' без копирования. " + advice(variable) + SHARED));
            }
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    private boolean isHidden(FieldDeclaration field) {
        String getter = Annotations.find(field, GETTER).map(Object::toString).orElse("");
        return HIDDEN_ACCESS.stream().anyMatch(getter::contains);
    }

    private boolean hasSetter(ClassOrInterfaceDeclaration type, String field) {
        String setter = "set" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        return type.getMethodsByName(setter).stream()
                .anyMatch(method -> !method.isPrivate() && method.getParameters().size() == 1);
    }

    private Optional<String> findReturnedField(MethodDeclaration method) {
        List<Statement> statements = method.getBody().map(body -> (List<Statement>) body.getStatements()).orElse(List.of());
        if (statements.size() != 1 || !statements.get(0).isReturnStmt()) {
            return Optional.empty();
        }

        Optional<Expression> returned = statements.get(0).asReturnStmt().getExpression().map(Nodes::unwrap);
        if (returned.filter(Expression::isNameExpr).isPresent()) {
            return Optional.of(returned.get().asNameExpr().getNameAsString());
        }
        return returned
                .filter(value -> value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr())
                .map(value -> value.asFieldAccessExpr().getNameAsString());
    }

    private String advice(VariableDeclarator field) {
        if (field.getType().isArrayType()) {
            return field.getType().asArrayType().getComponentType().isArrayType()
                    ? "Если массив должен быть защищён, скопируйте также вложенные массивы."
                    : "Если внешний код не должен менять массив, верните его копию через clone().";
        }
        if (LocalTypes.typeName(field.getType()).equals("Date")) {
            return "Для защиты от изменения даты рассмотрите копию или неизменяемый тип времени.";
        }
        return "Если потребители не должны менять коллекцию, верните копию или неизменяемое представление.";
    }

    private boolean copiedByTestConsumer(SourceFile file, ClassOrInterfaceDeclaration type,
                                         MethodDeclaration method, ProjectClasses classes) {
        if (!type.isPrivate() || !method.isProtected() || !Annotations.has(method, "Override")
                || !TestClasses.isFixture(file, type)) {
            return false;
        }
        ClassOrInterfaceDeclaration parent = classes.parent(type).orElse(null);
        if (parent == null || parent.getMethodsByName(method.getNameAsString()).stream()
                .noneMatch(base -> base.isProtected() && base.getParameters().isEmpty())) {
            return false;
        }
        boolean found = false;
        for (ClassOrInterfaceDeclaration owner : List.of(parent, type)) {
            if (owner.findFirst(MethodReferenceExpr.class, ref -> ref.getIdentifier().equals(method.getNameAsString())).isPresent()) {
                return false;
            }
            for (MethodCallExpr call : owner.findAll(MethodCallExpr.class)) {
                if (!call.getNameAsString().equals(method.getNameAsString()) || !call.getArguments().isEmpty()) {
                    continue;
                }
                if (!(call.getParentNode().orElse(null) instanceof ObjectCreationExpr copy)
                        || !COPY_CONSTRUCTORS.contains(copy.getType().getNameAsString())
                        || copy.getArguments().size() != 1 || copy.getArgument(0) != call
                        || classes.resolve(copy.getType()).isPresent()) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    private boolean isMutable(VariableDeclarator field) {
        if (!MUTABLE_TYPES.contains(LocalTypes.typeName(field.getType())) && !field.getType().isArrayType()) {
            return false;
        }
        if (field.getInitializer().filter(value -> !isImmutable(value)).isPresent()) {
            return true;
        }
        List<Expression> writes = field.findAncestor(ClassOrInterfaceDeclaration.class).stream()
                .flatMap(type -> type.findAll(AssignExpr.class).stream())
                .filter(assignment -> LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == field)
                .map(AssignExpr::getValue).toList();
        return field.getInitializer().isEmpty() && writes.isEmpty() || writes.stream().anyMatch(value -> !isImmutable(value));
    }

    private boolean isImmutable(Expression value) {
        if (!(Nodes.unwrap(value) instanceof MethodCallExpr call)) {
            return false;
        }
        String method = call.getNameAsString();
        if (READ_ONLY_COLLECTIONS.contains(method)) {
            return MethodCalls.isStaticCallOn(call, "java.util.Collections");
        }
        if (method.equals("of") || method.equals("ofEntries") || method.equals("copyOf")) {
            return MethodCalls.isStaticCallOn(call, "java.util.List") || MethodCalls.isStaticCallOn(call, "java.util.Set")
                    || MethodCalls.isStaticCallOn(call, "java.util.Map");
        }
        return method.equals("toList") && call.getArguments().isEmpty() && !Types.isDeclaredInProject(call)
                && call.getScope().flatMap(LocalTypes::typeOf).filter("Stream"::equals).isPresent();
    }
}
