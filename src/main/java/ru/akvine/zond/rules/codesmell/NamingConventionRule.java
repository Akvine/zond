package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.type.TypeParameter;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.DerivedQueries;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class NamingConventionRule extends AbstractRule {
    private static final RuleParameter SHORT_TYPE_PARAMETERS = new RuleParameter("short-type-parameters", 0,
            "Требовать одну заглавную букву с необязательным числом в имени параметра типа (0 выключено, 1 включено)");
    private static final Pattern TYPE_PARAMETER = Pattern.compile("[A-Z][0-9]*");
    private static final Pattern UPPER_CAMEL_CASE = Pattern.compile("^[A-Z][a-zA-Z0-9]*$");
    private static final Pattern LOWER_CAMEL_CASE = Pattern.compile("^[a-z][a-zA-Z0-9]*$");
    private static final Pattern CONSTANT_CASE = Pattern.compile("^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$");
    private static final Pattern NESTED_PATH = Pattern.compile("[a-z][A-Za-z0-9]*By[A-Z][A-Za-z0-9]*(_[A-Z][A-Za-z0-9]*)+");
    private static final Pattern PACKAGE = Pattern.compile("^_*[a-z][a-z0-9_]*(\\._*[a-z][a-z0-9_]*)*$");

    // static final, но по общепринятой практике пишутся не как константы
    private static final Set<String> CONSTANT_EXCEPTIONS = Set.of("serialVersionUID", "log", "logger");
    // Неизменяемые значения: настоящая константа такого типа пишется как UPPER_SNAKE_CASE
    private static final Set<String> CONSTANT_TYPES = Set.of(
            "int", "long", "short", "byte", "char", "double", "float", "boolean", "Integer", "Long", "Short", "Byte",
            "Character", "Double", "Float", "Boolean", "String", "BigDecimal", "BigInteger", "Duration", "Pattern");

    // Безымянная переменная
    private static final String UNNAMED = "_";

    @Override
    public String code() {
        return RuleCodes.NAMING_CONVENTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет соглашения об именах классов, методов, полей, переменных, пакетов и параметров типа";
    }

    @Override
    public List<RuleParameter> parameters() {
        return List.of(SHORT_TYPE_PARAMETERS);
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        CompilationUnit unit = sourceFile.unit();
        List<Violation> violations = new ArrayList<>();
        boolean shortNames = value(SHORT_TYPE_PARAMETERS) > 0;

        unit.getPackageDeclaration()
                .filter(declaration -> !PACKAGE.matcher(declaration.getNameAsString()).matches())
                .ifPresent(declaration -> violations.add(violation(sourceFile, declaration,
                        "Имя пакета '" + declaration.getNameAsString() + "' должно быть в нижнем регистре")));

        for (Node node : sourceFile.nodesOf(Node.class)) {
            if (node instanceof TypeDeclaration<?> type) {
                check(sourceFile, type, type.getNameAsString(), UPPER_CAMEL_CASE,
                        "Имя типа", "UpperCamelCase", violations);
            } else if (node instanceof EnumConstantDeclaration constant) {
                check(sourceFile, constant, constant.getNameAsString(), CONSTANT_CASE,
                        "Имя константы enum", "UPPER_SNAKE_CASE", violations);
            } else if (node instanceof MethodDeclaration method) {
                // В тестах имена методов с подчеркиваниями - распространенный стиль
                if (!TestClasses.isFixture(sourceFile, method) && !isNestedPropertyQuery(method)) {
                    check(sourceFile, method, method.getNameAsString(), LOWER_CAMEL_CASE,
                            "Имя метода", "lowerCamelCase", violations);
                }
            } else if (shortNames && node instanceof TypeParameter parameter) {
                check(sourceFile, parameter, parameter.getNameAsString(), TYPE_PARAMETER,
                        "Имя параметра типа", "T, K, V или T1", violations);
            } else if (node instanceof Parameter parameter) {
                check(sourceFile, parameter, parameter.getNameAsString(), LOWER_CAMEL_CASE,
                        "Имя параметра", "lowerCamelCase", violations);
            } else if (node instanceof VariableDeclarator variable) {
                checkVariable(sourceFile, variable, violations);
            }
        }

        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    private boolean isNestedPropertyQuery(MethodDeclaration method) {
        String name = method.getNameAsString();
        return name.contains("_") && method.getBody().isEmpty() && NESTED_PATH.matcher(name).matches()
                && DerivedQueries.parse(name).isPresent()
                && method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type
                && Queries.isSpringDataRepository(type);
    }

    private boolean isLiteralConstant(VariableDeclarator variable) {
        return CONSTANT_CASE.matcher(variable.getNameAsString()).matches()
                && variable.getInitializer()
                .filter(value -> value.isLiteralExpr() && !value.isNullLiteralExpr())
                .isPresent();
    }

    private void checkVariable(SourceFile sourceFile, VariableDeclarator variable, List<Violation> violations) {
        String name = variable.getNameAsString();
        Node parent = variable.getParentNode().orElse(null);

        if (parent instanceof FieldDeclaration field && field.isStatic() && field.isFinal()) {
            // static final Map<...> cache = new HashMap<>(), static final Service instance: изменяемое значение -
            // не константа, и lowerCamelCase для него обычен. Число и строка в lowerCamelCase - уже константа
            boolean mutableValue = !CONSTANT_TYPES.contains(LocalTypes.typeName(variable.getType()));
            if (!CONSTANT_EXCEPTIONS.contains(name)
                    && !(mutableValue && LOWER_CAMEL_CASE.matcher(name).matches())) {
                check(sourceFile, variable, name, CONSTANT_CASE, "Имя константы", "UPPER_SNAKE_CASE", violations);
            }
        } else if (parent instanceof FieldDeclaration field) {
            // public static int DEFAULT_LIMIT = 100 - константа без final: о пропущенном final сообщает jr:35
            if (field.isPublic() && field.isStatic() && CONSTANT_CASE.matcher(name).matches()) {
                return;
            }
            // private final int MAX_SIZE = 200 - константа без static: имя у нее верное, о пропущенном static
            // сообщает jr:500
            if (field.isFinal() && !field.isStatic() && isLiteralConstant(variable)) {
                return;
            }
            check(sourceFile, variable, name, LOWER_CAMEL_CASE, "Имя поля", "lowerCamelCase", violations);
        } else if (parent instanceof VariableDeclarationExpr declaration
                && !(declaration.isFinal() && isLiteralConstant(variable))) {
            check(sourceFile, variable, name, LOWER_CAMEL_CASE, "Имя переменной", "lowerCamelCase", violations);
        }
    }

    private void check(
            SourceFile sourceFile,
            Node node,
            String name,
            Pattern pattern,
            String subject,
            String style,
            List<Violation> violations) {
        if (!UNNAMED.equals(name) && !pattern.matcher(name).matches()) {
            violations.add(violation(sourceFile, node, subject + " '" + name + "' должно быть в стиле " + style));
        }
    }
}
