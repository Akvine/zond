package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Запросы Spring Data: аннотация @Query на методе репозитория и ее настройки
 */
@UtilityClass
public class Queries {
    private static final String NATIVE_ANNOTATION = "NativeQuery";
    private static final Set<String> QUERY_ANNOTATIONS = Set.of("Query", NATIVE_ANNOTATION);
    private static final String VALUE = "value";
    private static final String NATIVE_QUERY = "nativeQuery";
    private static final String REPOSITORY_SUFFIX = "Repository";
    private static final String REPOSITORY_DEFINITION = "RepositoryDefinition";
    // Глубина цепочки своих базовых интерфейсов репозитория
    private static final int MAX_DEPTH = 5;

    public Optional<AnnotationExpr> find(MethodDeclaration method) {
        return Annotations.find(method, QUERY_ANNOTATIONS).filter(query -> !QueryDialects.nonRelational(query));
    }

    /**
     * @return текст запроса, если все его части известны
     */
    public Optional<String> text(AnnotationExpr query) {
        Optional<Expression> value = query.isSingleMemberAnnotationExpr()
                ? Optional.of(query.asSingleMemberAnnotationExpr().getMemberValue())
                : member(query, VALUE);
        return value.flatMap(QueryTexts::constant);
    }

    public Optional<String> countQuery(AnnotationExpr query) {
        return member(query, "countQuery").flatMap(QueryTexts::constant).filter(text -> !text.isBlank());
    }

    public boolean isNative(AnnotationExpr query) {
        return NATIVE_ANNOTATION.equals(query.getName().getIdentifier())
                || member(query, NATIVE_QUERY).flatMap(ConstantValues::condition).orElse(false);
    }

    public Optional<Expression> member(AnnotationExpr annotation, String name) {
        if (!annotation.isNormalAnnotationExpr()) {
            return Optional.empty();
        }
        return annotation.asNormalAnnotationExpr().getPairs().stream()
                .filter(pair -> name.equals(pair.getNameAsString()))
                .map(MemberValuePair::getValue)
                .findFirst();
    }

    /**
     * @return true для интерфейса репозитория: по имени (UserRepository, OrderDao) либо по предку (JpaRepository)
     */
    public boolean isRepositoryInterface(ClassOrInterfaceDeclaration type) {
        return type.isInterface() && (Repositories.isRepository(type.getNameAsString())
                || type.getExtendedTypes().stream().anyMatch(parent -> parent.getNameAsString().endsWith(REPOSITORY_SUFFIX)));
    }

    /**
     * @return true для репозитория Spring Data: интерфейс наследует Repository библиотеки (JpaRepository,
     * CrudRepository) прямо либо через свой базовый интерфейс. Свой {@code Dao<T>} с методом findByFilter -
     * обычный интерфейс: запрос по имени его метода Spring не строит
     */
    public boolean isSpringDataRepository(ClassOrInterfaceDeclaration type, ProjectClasses classes) {
        return isSpringDataRepository(type, classes::resolve, MAX_DEPTH);
    }

    public boolean isSpringDataRepository(ClassOrInterfaceDeclaration type) {
        ProjectDeclarations declarations = ProjectDeclarations.of(type);
        return isSpringDataRepository(type, parent -> declarations.find(parent.getNameWithScope(), parent)
                .filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast), MAX_DEPTH);
    }

    private boolean isSpringDataRepository(ClassOrInterfaceDeclaration type,
                                           Function<ClassOrInterfaceType, Optional<ClassOrInterfaceDeclaration>> resolve,
                                           int depth) {
        if (!type.isInterface()) {
            return false;
        }
        if (Annotations.has(type, REPOSITORY_DEFINITION)) {
            return true;
        }
        for (ClassOrInterfaceType parent : type.getExtendedTypes()) {
            Optional<ClassOrInterfaceDeclaration> own = resolve.apply(parent);
            if (own.isEmpty() ? parent.getNameAsString().endsWith(REPOSITORY_SUFFIX)
                    : depth > 0 && isSpringDataRepository(own.get(), resolve, depth - 1)) {
                return true;
            }
        }
        return false;
    }
}
