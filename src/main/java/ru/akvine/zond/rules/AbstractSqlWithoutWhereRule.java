package ru.akvine.zond.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.JdbcBatchRows;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.StringLiterals;
import ru.akvine.zond.rules.support.TestDataSources;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * SQL / JPQL-запрос на изменение данных без условия WHERE.
 * Проверяются только строки, известные целиком. Если к запросу приклеивается переменная,
 * условие может дописываться в ней.
 */
public abstract class AbstractSqlWithoutWhereRule extends AbstractRule {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private static final Set<String> QUERY_ANNOTATIONS = Set.of("Query", "NativeQuery", "NamedQuery", "NamedNativeQuery",
            "Update", "Delete", "SQLUpdate", "SQLDelete", "SQLDeleteAll");
    private static final Set<String> QUERY_METHODS = Set.of(
            "update", "batchUpdate", "execute", "executeUpdate", "executeLargeUpdate", "executeQuery", "addBatch", "prepareStatement",
            "createQuery", "createNativeQuery", "createMutationQuery", "createNativeMutationQuery", "query", "sql");
    private static final Set<String> MIGRATION_TYPES = Set.of(
            "CustomTaskChange", "CustomSqlChange", "BaseJavaMigration", "JavaMigration", "AbstractTaskChange");
    private static final Pattern QUERY_VARIABLE = Pattern.compile(".*(sql|query|hql|jpql).*", Pattern.CASE_INSENSITIVE);

    /**
     * @return шаблон, которому соответствует запрос этого вида целиком
     */
    protected abstract Pattern statement();

    /**
     * @return текст нарушения
     */
    protected abstract String message(String sql);

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> findings = new ArrayList<>();
        Set<String> declarations = new HashSet<>();
        for (StringLiterals.LiteralText literal : StringLiterals.findComplete(sourceFile.unit())) {
            if (isSqlContext(literal.node()) && !isJavaMigration(literal.node()) && unrestricted(literal.text())
                    && !SqlSources.usedFragment(literal.node()) && !TestDataSources.inMemory(sourceFile, literal.node())) {
                findings.add(violation(sourceFile, literal.node(), message(normalize(literal.text()))));
                if (literal.node().findAncestor(VariableDeclarator.class).isPresent()) {
                    declarations.add(literal.text());
                }
            }
        }
        // Константа из другого класса или составной запрос из констант. Литералы уже проверены выше.
        for (SqlSources.Query query : SqlSources.javaQueries(sourceFile)) {
            Node use = query.node().orElseThrow();
            if (use instanceof Expression value
                    && StringLiterals.textOf(value).isEmpty() && !declarations.contains(query.text())
                    && !isJavaMigration(use) && unrestricted(query.text()) && !TestDataSources.inMemory(sourceFile, use)) {
                findings.add(violation(sourceFile, use, message(normalize(query.text()))));
            }
        }
        return findings.stream().distinct().toList();
    }

    public boolean unrestricted(String sql) {
        SqlTokens tokens = SqlTokens.parse(sql);
        if (!tokens.unrestrictedChange()) {
            return false;
        }
        int start = tokens.tokens().get(tokens.command()).start();
        int where = tokens.find(tokens.command() + 1, 0, "where");
        int boundary = where >= 0 ? where : tokens.find(tokens.command() + 1, 0, "returning");
        int end = boundary < 0 ? sql.length() : tokens.tokens().get(boundary).start();
        String command = normalize(SqlLexer.maskLiterals(sql.substring(start, end)));
        return statement().matcher(command).matches();
    }

    /**
     * Миграция данных на Java (CustomTaskChange в Liquibase, JavaMigration во Flyway) меняет все строки
     * намеренно: это то же, что UPDATE в файле миграции
     */
    private boolean isJavaMigration(Node literal) {
        return literal.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> Stream.concat(type.getImplementedTypes().stream(), type.getExtendedTypes().stream())
                        .anyMatch(parent -> MIGRATION_TYPES.contains(parent.getNameAsString())))
                .isPresent();
    }

    // Строка должна стоять там, где ждут запрос: иначе под правило попадет сообщение вида "delete from list failed"
    private boolean isSqlContext(Node literal) {
        Node parent = literal.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr || parent instanceof MemberValuePair) {
            parent = parent.getParentNode().orElse(null);
        }

        if (parent instanceof AnnotationExpr annotation) {
            return QUERY_ANNOTATIONS.contains(annotation.getName().getIdentifier());
        }
        if (parent instanceof MethodCallExpr call) {
            return QUERY_METHODS.contains(call.getNameAsString()) && !JdbcBatchRows.empty(call);
        }
        return parent instanceof VariableDeclarator variable
                && QUERY_VARIABLE.matcher(variable.getNameAsString()).matches();
    }

    private String normalize(String sql) {
        return WHITESPACE.matcher(sql).replaceAll(" ").trim();
    }
}
