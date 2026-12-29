package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.types.ResolvedType;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Код, который Lombok дописывает при компиляции и которого поэтому нет в исходниках: геттеры и сеттеры,
 * builder, методы with..., поле логгера. Решатель типов о нем не знает - здесь он восстанавливается по аннотациям.
 */
@UtilityClass
public class Lombok {
    private static final String WITH = "With";
    private static final String CLEANUP = "Cleanup";
    private static final String VAL = "val";

    private static final Set<String> BUILDER_ANNOTATIONS = Set.of("Builder", "SuperBuilder");

    // Аннотация -> простое имя типа поля log, которое она создает
    private static final Map<String, String> LOGGER_TYPES = Map.of(
            "Slf4j", "Logger",
            "XSlf4j", "XLogger",
            "Log4j", "Logger",
            "Log4j2", "Logger",
            "Log", "Logger",
            "JBossLog", "Logger",
            "Flogger", "FluentLogger",
            "CommonsLog", "Log",
            "CustomLog", "Logger");
    private static final String LOGGER_FIELD = "log";

    private static final String WITH_PREFIX = "with";
    private static final String BUILDER = "builder";
    private static final String TO_BUILDER = "toBuilder";
    private static final String BUILD = "build";


    /**
     * @return тип вызова метода, который создаст Lombok: user.getName(), user.setName("x") с chain,
     * user.withName("x"), User.builder().name("x").build(); пусто, если это не такой вызов
     */
    public Optional<ResolvedType> resolve(Expression expression) {
        if (!expression.isMethodCallExpr()) {
            return Optional.empty();
        }
        MethodCallExpr call = expression.asMethodCallExpr();
        if (call.getArguments().isEmpty() && call.getScope().filter(Expression::isMethodCallExpr).isPresent()) {
            Optional<ResolvedType> built = builtType(call);
            if (built.isPresent()) {
                return built;
            }
        }

        Optional<TypeDeclaration<?>> owner = ownerOf(call);
        if (owner.isEmpty()) {
            return Optional.empty();
        }
        return switch (call.getArguments().size()) {
            case 0 -> LombokAccessors.of(owner.get()).getter(call.getNameAsString()).flatMap(Types::resolve);
            case 1 -> LombokAccessors.of(owner.get()).chainedSetter(call.getNameAsString()) || isWith(call, owner.get())
                    ? call.getScope().flatMap(Types::resolve)
                    : Optional.empty();
            default -> Optional.empty();
        };
    }

    /**
     * @return простое имя типа для того, что решателю не найти даже с подсказкой: поле log от @Slf4j
     * имеет тип из библиотеки логирования, которой среди исходников нет
     */
    public Optional<String> typeName(Expression expression) {
        boolean isLogger = expression.isNameExpr() && LOGGER_FIELD.equals(expression.asNameExpr().getNameAsString())
                || expression.isFieldAccessExpr()
                && expression.asFieldAccessExpr().getScope().isThisExpr()
                && LOGGER_FIELD.equals(expression.asFieldAccessExpr().getNameAsString());
        if (!isLogger) {
            return Optional.empty();
        }

        Node current = expression.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> type) {
                Optional<String> logger = type.getAnnotations().stream()
                        .map(Lombok::nameOf)
                        .filter(LOGGER_TYPES::containsKey)
                        .map(LOGGER_TYPES::get)
                        .findFirst();
                if (logger.isPresent()) {
                    return logger;
                }
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    /**
     * @return true для val из Lombok: тип такой переменной берется из инициализатора, как у var
     */
    public boolean isVal(Type type) {
        return type.isClassOrInterfaceType() && VAL.equals(type.asClassOrInterfaceType().getNameAsString());
    }

    /**
     * @return true, если Lombok создаст для поля сеттер: @Setter либо @Data на классе или @Setter на поле
     */
    public boolean hasSetter(TypeDeclaration<?> owner, FieldDeclaration field) {
        return LombokAccessors.of(owner).hasSetter(field);
    }

    /**
     * @return true для переменной с @Cleanup: Lombok сам закроет ее в конце блока
     */
    public boolean isCleanedUp(VariableDeclarator variable) {
        return variable.getParentNode()
                .filter(parent -> parent instanceof VariableDeclarationExpr)
                .map(parent -> (VariableDeclarationExpr) parent)
                .filter(declaration -> has(declaration, CLEANUP))
                .isPresent();
    }

    // Класс, у которого вызван метод: тип получателя, а для вызова без получателя и this.x() - свой класс
    private Optional<TypeDeclaration<?>> ownerOf(MethodCallExpr call) {
        Optional<Expression> scope = call.getScope().map(Nodes::unwrap);
        if (scope.isPresent() && !scope.get().isThisExpr()) {
            return Types.projectType(scope.get());
        }

        Node current = call.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> type) {
                return Optional.of(type);
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    /**
     * @return тип поля, записанный в коде, если вызов - геттер, который создаст Lombok: по нему видно и то, чем
     * параметризована коллекция ({@code List<Item>} у order.getItems())
     */
    public Optional<Type> getterFieldType(MethodCallExpr call) {
        if (!call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Optional<TypeDeclaration<?>> target = ownerOf(call).or(() -> call.getScope()
                .flatMap(LibraryTypes::declared)
                .flatMap(Type::toClassOrInterfaceType)
                .filter(type -> LibraryTypes.parameter(type, type.getNameAsString()).isEmpty())
                .flatMap(type -> ProjectDeclarations.of(type).find(type.getNameWithScope(), type)));
        return target.filter(owner -> DeclaredMembers.of(owner).methods(call.getNameAsString()).stream()
                        .noneMatch(method -> method.getParameters().isEmpty()))
                .flatMap(owner -> LombokAccessors.of(owner).getter(call.getNameAsString()));
    }

    // user.withName("x") возвращает копию того же типа
    private boolean isWith(MethodCallExpr call, TypeDeclaration<?> owner) {
        String method = call.getNameAsString();
        return method.startsWith(WITH_PREFIX)
                && findField(owner, propertyName(method, WITH_PREFIX))
                .filter(field -> has(owner, WITH) || has(field, WITH))
                .isPresent();
    }

    // User.builder().name("x").build() и user.toBuilder().name("x").build(): идем по цепочке к ее началу
    public Optional<ResolvedType> builtType(MethodCallExpr build) {
        Expression current = build.getScope().map(Nodes::unwrap).orElse(null);
        while (current instanceof MethodCallExpr call) {
            Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
            if (call.getArguments().isEmpty() && scope != null) {
                boolean copy = TO_BUILDER.equals(call.getNameAsString());
                Optional<ResolvedType> owner = Optional.empty();
                if (copy) {
                    owner = Types.resolve(scope);
                } else if (scope.isNameExpr() && LocalTypes.findDeclaration(scope).isEmpty()) {
                    owner = Types.resolveTypeName(scope.asNameExpr());
                }
                if (owner.isPresent()) {
                    return builderResult(owner.get(), call.getNameAsString(), build.getNameAsString(), copy);
                }
            }
            current = scope;
        }
        return Optional.empty();
    }

    /** На фабрике тип результата задаётся возвращаемым типом метода, а не классом фабрики. */
    public Optional<ResolvedType> builderResult(ResolvedType owner, String factory, String terminal, boolean copy) {
        TypeDeclaration<?> declaration = Types.projectType(owner).orElse(null);
        if (declaration == null || declaration.getMethodsByName(factory).stream()
                .anyMatch(method -> method.getParameters().isEmpty())) {
            return Optional.empty();
        }
        if (matchesBuilder(declaration, factory, terminal, copy)) {
            return Optional.of(owner);
        }
        for (BodyDeclaration<?> member : declaration.getMembers()) {
            if (!(member.isConstructorDeclaration() || member.isMethodDeclaration())
                    || !matchesBuilder(member, factory, terminal, copy)) {
                continue;
            }
            return member instanceof MethodDeclaration method ? Types.resolve(method.getType()) : Optional.of(owner);
        }
        return Optional.empty();
    }

    public boolean matchesBuilder(BodyDeclaration<?> declaration, String factory, String terminal, boolean copy) {
        for (AnnotationExpr annotation : declaration.getAnnotations()) {
            if (!BUILDER_ANNOTATIONS.contains(nameOf(annotation))) {
                continue;
            }
            String annotationPackage = nameOf(annotation).equals("Builder") ? "lombok" : "lombok.experimental";
            if (!AnnotationOrigin.matches(annotation, annotationPackage)) {
                continue;
            }
            String build = Queries.member(annotation, "buildMethodName").map(Evidence::literal).orElse(BUILD);
            if (!terminal.equals(build)) {
                continue;
            }
            if (copy) {
                return LombokAccessors.Options.flag(annotation, "toBuilder").orElse(false);
            }
            String entry = Queries.member(annotation, "builderMethodName").map(Evidence::literal).orElse(BUILDER);
            return factory.equals(entry);
        }
        return false;
    }

    private Optional<FieldDeclaration> findField(TypeDeclaration<?> owner, String name) {
        return owner.getFields().stream()
                .filter(field -> field.getVariables().stream()
                        .anyMatch(variable -> variable.getNameAsString().equals(name)))
                .findFirst();
    }

    // getName -> name
    private String propertyName(String method, String prefix) {
        if (method.length() == prefix.length()) {
            return "";
        }
        String name = method.substring(prefix.length());
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private boolean has(NodeWithAnnotations<?> node, String annotation) {
        return node.getAnnotations().stream().map(Lombok::nameOf).anyMatch(annotation::equals);
    }

    // lombok.Getter -> Getter
    private String nameOf(AnnotationExpr annotation) {
        return annotation.getName().getIdentifier();
    }
}
