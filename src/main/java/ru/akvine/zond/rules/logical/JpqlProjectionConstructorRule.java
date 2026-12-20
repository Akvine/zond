package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.JpqlProjectionTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

@Component
public class JpqlProjectionConstructorRule extends EnterpriseRule {
    private static final Pattern PROJECTION = Pattern.compile("(?i)\\bnew\\s");
    private static final Set<String> GENERATED = Set.of("Value", "Data", "Builder", "SuperBuilder",
            "AllArgsConstructor", "NoArgsConstructor", "RequiredArgsConstructor", "Generated");

    public JpqlProjectionConstructorRule() {
        super(RuleCodes.JPQL_PROJECTION_CONSTRUCTOR_RULE_CODE,
                "Число или типы аргументов JPQL-проекции несовместимы с конструкторами DTO",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (SqlSources.Query query : SqlSources.of(scan.context())) {
            if (!query.nativeSql() && query.node().isPresent() && PROJECTION.matcher(query.text()).find()) {
                inspectQuery(scan, query);
            }
        }
    }

    public void inspectQuery(Review scan, SqlSources.Query query) {
        SqlTokens sql = SqlTokens.parse(query.text());
        if (!sql.singleStatement() || !sql.is(sql.command(), "select")) {
            return;
        }
        JpqlProjectionTypes types = new JpqlProjectionTypes(query.text(), sql, scan.classes());
        for (int i = 1; i < sql.size(); i++) {
            if (!sql.is(i, "new") || !sql.identifier(i + 1)) {
                continue;
            }
            int open = sql.qualifiedNameEnd(i + 1) + 1;
            int close = sql.close(open);
            if (close < 0) {
                continue;
            }
            String name = query.text().substring(sql.tokens().get(i + 1).start(), sql.tokens().get(open - 1).end());
            if (name.equalsIgnoreCase("map") || name.equalsIgnoreCase("list")) {
                continue;
            }
            int count = argumentCount(sql, open, close);
            query.node().flatMap(use -> ProjectDeclarations.of(use).find(name, use))
                    .filter(type -> !name.contains(".") || type.getFullyQualifiedName().filter(name::equals).isPresent())
                    .ifPresent(type -> {
                        Set<Integer> arities = constructorSizes(type);
                        if (count >= 0 && !arities.isEmpty() && !arities.contains(count)) {
                            scan.report(query.file(), query.line(), "Проекция new " + name + " получает аргументов "
                                    + count + ". Число параметров доступных конструкторов " + arities);
                        } else if (count > 0 && arities.contains(count)) {
                            types.mismatch(type, open, close).ifPresent(reason ->
                                    scan.report(query.file(), query.line(), "Проекция new " + name + ", " + reason));
                        }
                    });
        }
    }

    // NULL — полноценный аргумент. Запятые в функциях, литералах и вложенных проекциях не разделяют аргументы.
    public int argumentCount(SqlTokens sql, int open, int close) {
        int count = close == open + 1 ? 0 : 1;
        for (int i = open + 1; i < close; i++) {
            if (sql.depth(i) != sql.depth(open) + 1) {
                continue;
            }
            // Hibernate может заполнить свойства по именованным аргументам вместо вызова конструктора.
            if (sql.is(i, "as") || sql.symbol(i).startsWith("#{")) {
                return -1;
            }
            if (sql.is(i, ",")) {
                count++;
            }
        }
        return count;
    }

    public Set<Integer> constructorSizes(TypeDeclaration<?> type) {
        if (Annotations.hasAny(type, GENERATED)) {
            return Set.of();
        }
        Set<Integer> sizes = new TreeSet<>();
        if (type instanceof RecordDeclaration record) {
            if (record.getParameters().stream().anyMatch(Parameter::isVarArgs)) {
                return Set.of();
            }
            sizes.add(record.getParameters().size());
        } else if (!(type instanceof ClassOrInterfaceDeclaration dto) || dto.isInterface() || dto.isAbstract()) {
            return Set.of();
        }
        for (ConstructorDeclaration constructor : type.getConstructors()) {
            if (constructor.getParameters().stream().anyMatch(Parameter::isVarArgs)) {
                return Set.of();
            }
            sizes.add(constructor.getParameters().size());
        }
        return sizes.isEmpty() ? Set.of(0) : sizes;
    }
}
