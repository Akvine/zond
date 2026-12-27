package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithSimpleName;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.SourceFile;

import java.beans.Introspector;
import java.util.Optional;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@UtilityClass
public class JpaEntities {
    private final static String ENTITY = "Entity";
    private final static String TRANSACTIONAL = "Transactional";
    private final static List<String> PERSISTENCE_PACKAGES =
            List.of("jakarta.persistence", "javax.persistence", "org.springframework.data", "org.hibernate");

    // OrderRepository, OrderDao, EntityManager
    private final static Pattern PERSISTENCE_TYPE = Pattern.compile(".*(Repository|Dao|DAO)$|^EntityManager$|^Session$");
    public boolean persistenceAnnotation(AnnotationExpr annotation) {
        return AnnotationOrigin.matches(annotation, "jakarta.persistence")
                || AnnotationOrigin.matches(annotation, "javax.persistence");
    }

    public final static Set<String> RELATION_ANNOTATIONS =
            Set.of("OneToMany", "ManyToOne", "OneToOne", "ManyToMany", "ElementCollection");

    public List<ClassOrInterfaceDeclaration> findEntities(SourceFile sourceFile) {
        return sourceFile.nodesOf(ClassOrInterfaceDeclaration.class).stream()
                .filter(type -> !type.isInterface() && Annotations.has(type, ENTITY))
                .toList();
    }

    /**
     * @return поля-связи с другими сущностями: @OneToMany, @ManyToOne и т.п.
     */
    /**
     * Сущность, на которую ссылается тип в коде: сама либо в обертке - {@code List<Order>},
     * {@code ResponseEntity<Page<Order>>}. Класс ищется с учетом пакета и импортов файла: одноименный класс
     * другого пакета (DTO Product рядом с сущностью Product) сущностью не считается
     */
    public Optional<ClassOrInterfaceDeclaration> entityIn(Type type, ProjectClasses classes) {
        for (ClassOrInterfaceType usage : type.findAll(ClassOrInterfaceType.class)) {
            Optional<ClassOrInterfaceDeclaration> declared = classes.resolve(usage);
            if (declared.isPresent() && !declared.get().isInterface() && Annotations.has(declared.get(), ENTITY)) {
                return declared;
            }
        }
        return Optional.empty();
    }

    public List<FieldDeclaration> relationFields(ClassOrInterfaceDeclaration entity) {
        return entity.getFields().stream()
                .filter(field -> Annotations.hasAny(field, RELATION_ANNOTATIONS))
                .toList();
    }

    public Set<String> relationNames(ClassOrInterfaceDeclaration entity) {
        Set<String> names = entity.getFields().stream().filter(field -> Annotations.hasAny(field, RELATION_ANNOTATIONS)
                        || Annotations.has(field, "Any") || Annotations.has(field, "ManyToAny"))
                .flatMap(field -> field.getVariables().stream())
                .map(NodeWithSimpleName::getNameAsString)
                .collect(Collectors.toSet());
        entity.getMethods().stream().filter(method -> Annotations.hasAny(method, RELATION_ANNOTATIONS))
                .map(JpaEntities::getterName).flatMap(Optional::stream).forEach(names::add);
        return names;
    }

    public Optional<String> getterName(MethodDeclaration method) {
        String name = method.getNameAsString();
        if (method.isStatic() || !method.getParameters().isEmpty() || !name.startsWith("get") || name.length() <= 3) {
            return Optional.empty();
        }
        return Optional.of(Introspector.decapitalize(name.substring(3)));
    }

    /**
     * Типы не разрешаем, поэтому о том, что файл работает с БД, судим по косвенным признакам:
     * импорт JPA / Spring Data, зависимость-репозиторий или EntityManager, @Transactional.
     * Без этого любой getItems().size() пришлось бы считать обращением к связи сущности.
     */
    public boolean isPersistenceCode(CompilationUnit unit) {
        boolean importsPersistence = unit.getImports().stream()
                .map(importDeclaration -> importDeclaration.getNameAsString())
                .anyMatch(name -> PERSISTENCE_PACKAGES.stream().anyMatch(name::contains));
        if (importsPersistence) {
            return true;
        }

        boolean usesRepository = unit.findAll(ClassOrInterfaceType.class).stream()
                .map(ClassOrInterfaceType::getNameAsString)
                .anyMatch(type -> PERSISTENCE_TYPE.matcher(type).matches());
        return usesRepository || unit.findAll(AnnotationExpr.class).stream()
                .anyMatch(annotation -> TRANSACTIONAL.equals(annotation.getName().getIdentifier()));
    }

    /**
     * @return true, если у класса есть родитель: часть объявлений (@Id, @Version) может находиться в нем
     */
    public boolean hasParent(ClassOrInterfaceDeclaration entity) {
        return !entity.getExtendedTypes().isEmpty();
    }
}
