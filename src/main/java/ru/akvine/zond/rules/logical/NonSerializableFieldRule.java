package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.SerializationTypes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class NonSerializableFieldRule extends AbstractRule implements ProjectRule {
    // Типы JDK и распространенных библиотек, которые не сериализуются
    private static final Set<String> NOT_SERIALIZABLE = Set.of(
            "Thread", "InputStream", "OutputStream", "Reader", "Writer", "Socket", "Connection", "Statement",
            "ResultSet", "ExecutorService", "Executor", "Lock", "Stream", "Optional", "Logger",
            "DataSource", "EntityManager", "RestTemplate", "WebClient", "Process", "ClassLoader");

    @Override
    public String code() {
        return RuleCodes.NON_SERIALIZABLE_FIELD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет в классах Serializable поля, тип которых сериализовать нельзя";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (type.isInterface() || TestClasses.isInside(type)
                        || customSerialization(type)) {
                    continue;
                }
                boolean declaredContract = isSerializable(type, classes, new HashSet<>()).orElse(false);
                if (!declaredContract && !SerializationTypes.serializable(type)) {
                    continue;
                }
                for (FieldDeclaration field : type.getFields()) {
                    if (field.isStatic() || field.isTransient()) {
                        continue;
                    }
                    for (VariableDeclarator variable : field.getVariables()) {
                        findProblemType(variable, classes, declaredContract).ifPresent(problem -> violations.add(violation(sourceFile, variable,
                                "Поле '" + variable.getNameAsString() + "' класса Serializable '"
                                        + type.getNameAsString() + "' может содержать несериализуемый объект '"
                                        + problem + "'. Проверьте контракт Serializable или пометьте поле transient")));
                    }
                }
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

    public boolean customSerialization(ClassOrInterfaceDeclaration type) {
        return type.getMethods().stream().anyMatch(method -> !method.isStatic()
                && (method.getNameAsString().equals("writeReplace") && method.getParameters().isEmpty()
                || method.getNameAsString().equals("writeObject") && method.isPrivate()
                && method.getParameters().size() == 1
                && method.getParameter(0).getType().asString().endsWith("ObjectOutputStream")))
                || type.getFieldByName("serialPersistentFields").isPresent()
                || type.getImplementedTypes().stream().anyMatch(parent -> "Externalizable".equals(parent.getNameAsString()));
    }

    public Optional<String> findProblemType(VariableDeclarator variable, ProjectClasses classes,
                                            boolean declaredContract) {
        if (!variable.getType().isClassOrInterfaceType()) {
            return Optional.empty();
        }
        ClassOrInterfaceType declared = variable.getType().asClassOrInterfaceType();
        if (variable.getInitializer().orElse(null) instanceof ObjectCreationExpr creation
                && creation.getAnonymousClassBody().isEmpty()) {
            ClassOrInterfaceType concrete = creation.getType();
            Optional<Boolean> serializable = SerializationTypes.supportsSerialization(concrete);
            if (serializable.isPresent()) {
                if (!serializable.get()) {
                    return Optional.of(concrete.getNameAsString());
                }
                return declaredContract ? problemArgument(declared, classes) : Optional.empty();
            }
        }
        // Унаследованный из библиотеки контракт встречается у сервлетов и задач.
        // В этом случае одного имени поля или параметра типа недостаточно.
        if (!declaredContract) {
            return Optional.empty();
        }
        return problemType(declared, classes).or(() -> problemArgument(declared, classes));
    }

    public Optional<String> problemArgument(ClassOrInterfaceType declared, ProjectClasses classes) {
        return declared.getTypeArguments().stream().flatMap(List::stream)
                .filter(argument -> argument.isClassOrInterfaceType())
                .map(argument -> argument.asClassOrInterfaceType())
                .flatMap(argument -> problemType(argument, classes).stream())
                .findFirst();
    }

    public Optional<String> problemType(ClassOrInterfaceType type, ProjectClasses classes) {
        String name = type.getNameAsString();
        Optional<ClassOrInterfaceDeclaration> found = classes.find(name);
        if (found.isPresent()) {
            return found.filter(declaration -> !declaration.isInterface())
                    .flatMap(declaration -> isSerializable(declaration, classes, new HashSet<>()))
                    .filter(serializable -> !serializable).map(ignored -> name);
        }
        return NOT_SERIALIZABLE.contains(name) && !SerializationTypes.supportsSerialization(type).orElse(false)
                ? Optional.of(name) : Optional.empty();
    }

    /**
     * @return пусто, если судить нельзя: часть предков или интерфейсов лежит вне проекта и может быть Serializable
     */
    public Optional<Boolean> isSerializable(
            ClassOrInterfaceDeclaration type, ProjectClasses classes, Set<ClassOrInterfaceDeclaration> seen) {
        if (!seen.add(type)) {
            return Optional.of(false);
        }
        boolean unknown = false;
        List<ClassOrInterfaceType> parents = new ArrayList<>(type.getImplementedTypes());
        parents.addAll(type.getExtendedTypes());
        for (ClassOrInterfaceType parent : parents) {
            if (SerializationTypes.explicitMarker(parent, "java.io.Serializable") && SerializationTypes.marker(parent)) {
                return Optional.of(true);
            }
            Optional<ClassOrInterfaceDeclaration> declared = classes.find(parent.getNameAsString());
            if (declared.isEmpty()) {
                unknown = true;
                continue;
            }
            Optional<Boolean> inherited = isSerializable(declared.get(), classes, seen);
            if (inherited.isEmpty()) {
                unknown = true;
            } else if (inherited.get()) {
                return Optional.of(true);
            }
        }
        return unknown ? Optional.empty() : Optional.of(false);
    }
}
