package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;

import java.util.Set;

/** Резервное разрешение по объявлениям, если в classpath нет зависимостей Spring Data. */
public final class SpringDataTypes {
    private static final String PREFIX = "org.springframework.data.";
    private static final Set<String> CONTRACTS = Set.of(
            "Repository", "JpaRepository", "CrudRepository", "ListCrudRepository",
            "PagingAndSortingRepository", "ListPagingAndSortingRepository", "ReactiveCrudRepository",
            "ReactiveSortingRepository", "RxJava3CrudRepository", "MongoRepository", "ReactiveMongoRepository",
            "CassandraRepository", "ReactiveCassandraRepository", "ElasticsearchRepository",
            "ReactiveElasticsearchRepository", "R2dbcRepository", "Neo4jRepository", "ReactiveNeo4jRepository");

    private SpringDataTypes() {
    }

    public static boolean receiver(Expression scope) {
        return LocalTypes.findDeclaration(scope).filter(SpringDataTypes::declaration).isPresent();
    }

    public static boolean declaration(Node declaration) {
        Type type = null;
        if (declaration instanceof Parameter parameter) {
            type = parameter.getType();
        } else if (declaration instanceof VariableDeclarator variable) {
            type = variable.getType();
        }
        if (!(type instanceof ClassOrInterfaceType usage)) {
            return false;
        }
        if (contract(usage)) {
            return true;
        }
        ProjectDeclarations declarations = ProjectDeclarations.of(usage);
        TypeDeclaration<?> declared = declarations.find(usage.getNameWithScope(), usage).orElse(null);
        return declared != null && repository(declared);
    }

    public static boolean repository(TypeDeclaration<?> declaration) {
        return inheritsContract(declaration)
                || ProjectDeclarations.of(declaration).ancestors(declaration).stream().anyMatch(SpringDataTypes::inheritsContract)
                || Annotations.find(declaration, "RepositoryDefinition")
                        .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.data.repository"))
                        .isPresent();
    }

    public static boolean contract(ClassOrInterfaceType usage) {
        String name = usage.getNameAsString();
        if (!CONTRACTS.contains(name)) {
            return false;
        }
        if (usage.getScope().isPresent()) {
            return usage.getNameWithScope().startsWith(PREFIX);
        }
        if (ProjectDeclarations.of(usage).find(name, usage).isPresent()) {
            return false;
        }
        TypeImports imports = usage.findCompilationUnit().map(TypeImports::of).orElse(null);
        if (imports != null) {
            for (String imported : imports.explicit()) {
                if (imported.endsWith("." + name)) {
                    return imported.startsWith(PREFIX);
                }
            }
        }
        // Короткое Repository без импорта неоднозначно. В объявлениях Spring Data у него два параметра.
        return !name.equals("Repository")
                || usage.getTypeArguments().filter(arguments -> arguments.size() == 2).isPresent();
    }

    public static boolean inheritsContract(TypeDeclaration<?> declaration) {
        return ProjectDeclarations.declaredParents(declaration).stream().anyMatch(SpringDataTypes::contract);
    }
}
