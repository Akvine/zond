package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.TypeImports;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.cql.CqlJava;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Одинаковая запись @Query встречается в SQL, CQL, Cypher и документных репозиториях.
 * Исключаем из SQL только источники с определённым хранилищем. */
public final class QueryDialects {
    private static final Set<String> PACKAGES = Set.of("org.springframework.data.cassandra.repository",
            "org.springframework.data.mongodb.repository", "org.springframework.data.neo4j.repository.query",
            "org.springframework.data.neo4j.repository", "org.springframework.data.elasticsearch.annotations",
            "org.springframework.data.elasticsearch.repository", "org.springframework.data.couchbase.repository",
            "org.springframework.data.redis.repository");
    private static final Set<String> STORES = Set.of("CassandraRepository", "ReactiveCassandraRepository",
            "MongoRepository", "ReactiveMongoRepository", "Neo4jRepository", "ReactiveNeo4jRepository",
            "ElasticsearchRepository", "ReactiveElasticsearchRepository", "CouchbaseRepository");

    private QueryDialects() {
    }

    public static boolean nonRelational(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        return (name.equals("Query") || name.equals("Update")) && nonRelational(annotation, annotation.getNameAsString());
    }

    public static boolean nonRelationalRepository(ClassOrInterfaceDeclaration type) {
        for (ClassOrInterfaceType base : type.getExtendedTypes()) {
            if (STORES.contains(base.getNameAsString()) && nonRelational(base, base.getNameWithScope())) {
                return true;
            }
        }
        return false;
    }

    private static boolean nonRelational(Node usage, String written) {
        int dot = written.lastIndexOf('.');
        if (dot >= 0) {
            return PACKAGES.contains(written.substring(0, dot));
        }
        TypeImports imports = usage.findCompilationUnit().map(TypeImports::of).orElse(null);
        if (imports == null) {
            return false;
        }
        String suffix = "." + written;
        for (String imported : imports.explicit()) {
            if (imported.endsWith(suffix)) {
                return PACKAGES.contains(imported.substring(0, imported.length() - suffix.length()));
            }
        }
        for (String wildcard : imports.wildcards()) {
            if (PACKAGES.contains(wildcard) && matchingWildcard(wildcard, written)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchingWildcard(String owner, String name) {
        if (name.equals("Query")) {
            return !owner.endsWith("neo4j.repository") && !owner.endsWith("elasticsearch.repository")
                    && !owner.endsWith("redis.repository");
        }
        if (name.equals("Update")) {
            return owner.endsWith("mongodb.repository");
        }
        return STORES.contains(name);
    }

    /** Запрос может стоять в отдельной константе. SQL-точки использования этой же строки
     * будут независимо добавлены SqlSources. */
    public static Set<Node> otherSources(SourceFile source) {
        Set<Node> roots = Collections.newSetFromMap(new IdentityHashMap<>());
        CqlJava.inspect(source, (node, query) -> {
            Node target = node.getParentNode().filter(MethodCallExpr.class::isInstance).orElse(node);
            roots.add(target);
            if (target instanceof MethodCallExpr call && !call.getArguments().isEmpty()) {
                roots.add(LocalTypes.initialExpression(call.getArgument(0)));
            }
        });
        return roots;
    }

    public static boolean otherLiteral(Node node, Set<Node> roots) {
        Node current = node;
        while (current != null) {
            if (roots.contains(current)) {
                return true;
            }
            if (current instanceof AnnotationExpr annotation) {
                return nonRelational(annotation);
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }
}
