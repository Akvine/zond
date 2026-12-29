package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.StringLiterals;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** Наличие @Convert само по себе недостаточно. Проверяем направления чтения и записи и вид значения в миграции. */
public final class ConvertedColumns {
    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]{32,8192}");
    private static final Pattern ENCODED = Pattern.compile("[A-Za-z0-9+/]{40,8192}={0,2}");
    private final Map<Column, Mapping> mappings = new HashMap<>();

    public record Column(String table, String column) {
        public Column {
            table = table.toLowerCase(Locale.ROOT);
            column = column.toLowerCase(Locale.ROOT);
        }
    }

    public record Mapping(String schema, boolean converted) {
    }

    public ConvertedColumns(List<SourceFile> sources) {
        ProjectClasses classes = ProjectClasses.of(sources);
        for (SourceFile source : sources) {
            for (ClassOrInterfaceDeclaration entity : source.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (entity.getAnnotationByName("Entity").isEmpty() && entity.getAnnotationByName("Table").isEmpty()) {
                    continue;
                }
                EntityMapping.tableName(entity, classes).ifPresent(table -> index(entity, table, classes));
            }
        }
    }

    public void index(ClassOrInterfaceDeclaration entity, String table, ProjectClasses classes) {
        Optional<Expression> schemaExpression = Annotations.find(entity, "Table")
                .flatMap(annotation -> Queries.member(annotation, "schema"));
        String schema = schemaExpression.flatMap(StringLiterals::textOf).orElse("");
        boolean known = schemaExpression.isEmpty() || !schema.isBlank();
        for (EntityMapping.MappedField field : EntityMapping.fields(entity, classes)) {
            if (!CredentialValues.secretKey(field.column())) {
                continue;
            }
            boolean protectedValue = known && Annotations.find(field.field(), "Convert")
                    .filter(annotation -> protects(annotation, classes)).isPresent();
            mappings.merge(new Column(table, field.column()), new Mapping(schema, protectedValue),
                    (first, second) -> first.equals(second) ? first : new Mapping("", false));
        }
    }

    public boolean protects(AnnotationExpr annotation, ProjectClasses classes) {
        if (Queries.member(annotation, "disableConversion").filter(flag ->
                !flag.isBooleanLiteralExpr() || flag.asBooleanLiteralExpr().getValue()).isPresent()) {
            return false;
        }
        Optional<ClassOrInterfaceDeclaration> type = Queries.member(annotation, "converter")
                .filter(ClassExpr.class::isInstance).map(ClassExpr.class::cast)
                .flatMap(expr -> expr.getType().toClassOrInterfaceType()).flatMap(classes::resolve);
        return type.filter(converter -> converter.getImplementedTypes().stream()
                        .anyMatch(a -> a.getNameAsString().equals("AttributeConverter")))
                .filter(converter -> transforms(converter, "convertToDatabaseColumn", "encrypt")
                        && transforms(converter, "convertToEntityAttribute", "decrypt")).isPresent();
    }

    public boolean transforms(ClassOrInterfaceDeclaration converter, String method, String operation) {
        List<MethodDeclaration> methods = converter.getMethodsByName(method);
        if (methods.size() != 1 || methods.getFirst().getParameters().size() != 1) {
            return false;
        }
        MethodDeclaration declaration = methods.getFirst();
        List<ReturnStmt> returns = declaration.findAll(ReturnStmt.class, statement ->
                !Nodes.isInNestedScope(statement, declaration));
        boolean transformed = false;
        String parameter = declaration.getParameter(0).getNameAsString();
        for (ReturnStmt exit : returns) {
            Expression value = exit.getExpression().map(Nodes::unwrap).orElse(null);
            if (value == null || value.isNullLiteralExpr()) {
                continue;
            }
            if (value instanceof ConditionalExpr choice) {
                if (choice.getElseExpr().isNullLiteralExpr()) {
                    value = Nodes.unwrap(choice.getThenExpr());
                } else if (choice.getThenExpr().isNullLiteralExpr()) {
                    value = Nodes.unwrap(choice.getElseExpr());
                }
            }
            if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals(operation)
                    || call.getArguments().size() != 1 || !call.getArgument(0).isNameExpr()
                    || !call.getArgument(0).asNameExpr().getNameAsString().equals(parameter)) {
                return false;
            }
            transformed = true;
        }
        return transformed;
    }

    public boolean likelyProtected(String schema, String table, String column, String value) {
        if (mappings.isEmpty() || value.length() < 32) {
            return false;
        }
        Mapping mapping = mappings.get(new Column(table, column));
        if (mapping == null || !mapping.converted()
                || !mapping.schema().isBlank() && !mapping.schema().equalsIgnoreCase(schema)) {
            return false;
        }
        return value.length() % 2 == 0 && HEX.matcher(value).matches()
                || value.length() % 4 == 0 && ENCODED.matcher(value).matches() && InlineCredentials.looksEncoded(value);
    }
}
