package ru.akvine.zond.rules.support.mongo;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Аннотации MongoDB обрабатываются отдельно от одноимённых Query и Update из других модулей. */
public final class MongoSpring {
    private static final String BASE = "org.springframework.data.mongodb.";
    private static final String REPOSITORY = BASE + "repository.";
    private static final String INDEX = BASE + "core.index.";
    private final SourceFile file;
    private final MongoChecks checks;
    private final MongoNames names;

    private MongoSpring(SourceFile file, MongoChecks checks) {
        this.file = file;
        this.checks = checks;
        this.names = new MongoNames(file);
    }

    public static void inspect(SourceFile source, MongoChecks checks) {
        if (source.unit().getImports().stream().noneMatch(entry -> entry.getNameAsString().startsWith(BASE))
                && source.nodesOf(AnnotationExpr.class).stream().noneMatch(item -> item.getNameAsString().startsWith(BASE))) {
            return;
        }
        MongoSpring spring = new MongoSpring(source, checks);
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            spring.annotation(annotation);
        }
    }

    private void annotation(AnnotationExpr annotation) {
        String name = annotation.getNameAsString();
        if (names.matches(name, REPOSITORY + "Query")) {
            MongoMapping mapping = MongoMapping.repository(annotation);
            for (Expression query : AnnotationValues.expressions(annotation, Set.of("value"))) {
                MongoFilter.check(MongoTemplates.document(query), checks.at(file, query));
            }
            for (Expression fields : AnnotationValues.expressions(annotation, Set.of("fields"))) {
                MongoProjection.project(mapping.document(MongoTemplates.document(fields)), false, checks.at(file, fields));
            }
            for (Expression fields : AnnotationValues.expressions(annotation, Set.of("sort"))) {
                MongoProjection.sort(mapping.document(MongoTemplates.document(fields)), false, checks.at(file, fields));
            }
        } else if (names.matches(name, REPOSITORY + "Aggregation")) {
            pipeline(annotation, false);
        } else if (names.matches(name, REPOSITORY + "Update")) {
            pipeline(annotation, true);
            for (Expression update : AnnotationValues.expressions(annotation, Set.of("value", "update"))) {
                YamlNode document = MongoTemplates.document(update);
                MongoMutation.update(YamlNode.missing(), document, YamlNode.map(1, Map.of()), checks.at(file, update));
            }
        } else if (names.matches(name, INDEX + "CompoundIndex") || names.matches(name, INDEX + "Indexed")) {
            index(annotation, names.matches(name, INDEX + "Indexed"));
        }
    }

    private void pipeline(AnnotationExpr annotation, boolean update) {
        Set<String> attributes = update ? Set.of("pipeline") : Set.of("pipeline", "value");
        List<Expression> parts = AnnotationValues.expressions(annotation, attributes);
        List<YamlNode> stages = new ArrayList<>();
        List<Expression> locations = new ArrayList<>();
        for (Expression part : parts) {
            YamlNode stage = MongoTemplates.document(part);
            if (stage.isList()) {
                for (YamlNode inner : stage.items()) {
                    stages.add(inner);
                    locations.add(part);
                }
            } else {
                stages.add(stage);
                locations.add(part);
            }
        }
        MongoPipeline.check(YamlNode.list(1, stages), update, YamlNode.missing(),
                index -> checks.at(file, locations.get(index)));
    }

    private void index(AnnotationExpr annotation, boolean single) {
        Map<String, YamlNode> settings = new LinkedHashMap<>();
        for (String attribute : List.of("unique", "sparse")) {
            AnnotationValues.expressions(annotation, Set.of(attribute)).stream().findFirst()
                    .flatMap(ConstantValues::condition)
                    .ifPresent(value -> settings.put(attribute, YamlNode.scalar(1, value.toString(), ScalarType.BOOLEAN)));
        }
        AnnotationValues.expressions(annotation, Set.of("partialFilter")).stream().findFirst()
                .map(MongoTemplates::document).ifPresent(value -> settings.put("partialFilterExpression", value));
        YamlNode keys = single ? MongoFields.pair("field", MongoFields.number(1))
                : AnnotationValues.expressions(annotation, Set.of("def")).stream().findFirst()
                .map(MongoTemplates::document).orElse(YamlNode.missing());
        MongoIndexes.check(keys, YamlNode.map(1, settings), checks.at(file, annotation));
    }
}
