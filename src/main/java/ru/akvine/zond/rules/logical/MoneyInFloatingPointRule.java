package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SimpleName;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.QuantityMappings;
import ru.akvine.zond.rules.support.money.DecimalInputs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class MoneyInFloatingPointRule extends AbstractRule implements ProjectRule {
    private static final String AMOUNT = "amount";
    // LoanApiResourceSwagger.GetLoansResponse: класс только описывает JSON для OpenAPI, денег в нем не считают
    private static final String SCHEMA = "Schema";
    private static final Pattern DOCUMENTATION_CLASS = Pattern.compile(".*(Swagger|ApiDocs?|Documentation)$");
    private static final String PRICE = "price";
    private static final Set<String> FLOATING_TYPES = Set.of("double", "float", "Double", "Float");

    // Типы не разрешаем: о том, что в поле деньги, судим по имени
    private static final Pattern MONEY_NAME = Pattern.compile(
            ".*(price|amount|cost|balance|salary|fee|payment|money|revenue|discount|tax).*|^(total|sum)$",
            Pattern.CASE_INSENSITIVE);
    // Слова, которые встречаются и вне денег: стоимость запроса в планировщике (MATCH_COST), баланс нагрузки,
    // скидка в сглаживании (StupidBackoff.discount), сумма гистограммы. Деньги ли это, решает остальной файл
    // либо проект: в банковской системе amount у TellerTransaction - сумма, хотя в самом файле о деньгах ни слова
    private static final Pattern AMBIGUOUS_NAME =
            Pattern.compile(".*(cost|balance|discount|amount).*|^(total|sum)$", Pattern.CASE_INSENSITIVE);
    // Слова имени сравниваем целиком: tax в syntax и fee в feedback - не деньги
    private static final Set<String> MONEY_WORDS = Set.of(
            "price", "prices", "currency", "money", "payment", "payments", "invoice", "salary", "tax", "taxes",
            "revenue", "billing", "wallet", "cash", "budget", "fee", "fees", "refund", "checkout", "loan", "credit",
            "debit", "deposit", "bank", "finance", "financial", "purchase", "cart", "monetary");
    private static final Set<String> MONEY_TYPES = Set.of("BigDecimal", "Currency", "MonetaryAmount", "Money");
    private static final String BIG_DECIMAL = "BigDecimal";
    // Доля файлов проекта со словами о деньгах: в fineract и shopizer это десятки процентов, в Elasticsearch
    // и Bazel - доли процента
    private static final double MONEY_PROJECT_SHARE = 0.02;
    private static final Pattern WORD_BOUNDARY = Pattern.compile("_|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");
    // Коэффициент, а не сумма: indexBalanceFactor, RERANK_COST_WEIGHT, discountRatio
    private static final Pattern COEFFICIENT = Pattern.compile(
            ".*(factor|weight|ratio|coef|multiplier|threshold|percent|score|penalty|boost|share$|portion|fraction"
                    + "|proportion|probability).*",
            Pattern.CASE_INSENSITIVE);

    @Override
    public String code() {
        return RuleCodes.MONEY_IN_FLOATING_POINT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет денежные поля типа double и float";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        long moneyFiles = sourceFiles.stream().filter(sourceFile -> hasMoneyContext(sourceFile, false)).count();
        boolean moneyProject = moneyFiles >= Math.max(1, sourceFiles.size() * MONEY_PROJECT_SHARE);
        QuantityMappings quantities = new QuantityMappings(sourceFiles);
        Set<String> arithmetic = arithmeticInTests(sourceFiles);
        return sourceFiles.stream().flatMap(file -> check(file, moneyProject, quantities, arithmetic).stream()).toList();
    }

    private Set<String> arithmeticInTests(List<SourceFile> files) {
        Set<String> names = new HashSet<>();
        for (SourceFile file : files) {
            if (!ExecutionSources.test(file)) {
                continue;
            }
            for (SimpleName use : file.nodesOf(SimpleName.class)) {
                if (use.getParentNode().orElse(null) instanceof Expression
                        && use.findAncestor(BinaryExpr.class).isPresent()) {
                    names.add(use.getIdentifier());
                }
            }
        }
        return names;
    }

    private List<Violation> check(SourceFile sourceFile, boolean moneyProject,
                                  QuantityMappings quantities, Set<String> arithmetic) {
        List<Violation> violations = new ArrayList<>();
        for (FieldDeclaration field : sourceFile.nodesOf(FieldDeclaration.class)) {
            if (isApiDocumentation(field)) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                String type = LocalTypes.typeName(variable.getType());
                String name = variable.getNameAsString();
                if (FLOATING_TYPES.contains(type) && MONEY_NAME.matcher(name).matches()
                        && !COEFFICIENT.matcher(name).matches() && !isQuantity(variable, field)
                        && !isTolerance(sourceFile, variable, field) && !quantities.isQuantity(variable)
                        && (!AMBIGUOUS_NAME.matcher(name).matches() || moneyProject
                        || hasMoneyContext(sourceFile, true))) {
                    if (ExecutionSources.test(sourceFile)) {
                        if (field.isStatic() && field.isFinal() && !arithmetic.contains(name)
                                && variable.getInitializer().filter(DecimalInputs::exactLiteral).isPresent()) {
                            continue;
                        }
                        violations.add(violation(sourceFile, variable, "Тестовое поле '" + name + "' имеет тип " + type
                                + ". Для проверки округления задайте ожидаемую сумму с точностью тестируемого контракта.")
                                .withConfidence(Confidence.SUSPICION));
                    } else {
                        violations.add(violation(sourceFile, variable, "Поле '" + name + "' типа " + type
                                + " может представлять денежную сумму. Для точных расчётов рассмотрите BigDecimal"
                                + " или целое число минимальных денежных единиц."));
                    }
                }
            }
        }
        return violations;
    }

    // В файле есть что-то еще про деньги: цена, валюта, платеж, BigDecimal. По проекту BigDecimal не считаем:
    // им пользуются и для обычной точной арифметики
    private boolean hasMoneyContext(SourceFile sourceFile, boolean withBigDecimal) {
        return sourceFile.nodesOf(SimpleName.class).stream()
                .map(SimpleName::getIdentifier)
                .anyMatch(name -> MONEY_TYPES.contains(name) && (withBigDecimal || !BIG_DECIMAL.equals(name))
                        || Arrays.stream(WORD_BOUNDARY.split(name))
                        .anyMatch(word -> MONEY_WORDS.contains(word.toLowerCase(Locale.ROOT))));
    }

    // Класс с @Schema внутри LoanApiResourceSwagger: его экземпляров не создают, по нему строится описание API
    private boolean isApiDocumentation(FieldDeclaration field) {
        Optional<ClassOrInterfaceDeclaration> owner = field.findAncestor(ClassOrInterfaceDeclaration.class);
        Optional<ClassOrInterfaceDeclaration> outermost = owner;
        while (outermost.flatMap(type -> type.getParentNode())
                .filter(parent -> parent instanceof ClassOrInterfaceDeclaration).isPresent()) {
            outermost = outermost.flatMap(type -> type.getParentNode()).map(parent -> (ClassOrInterfaceDeclaration) parent);
        }
        return owner.filter(type -> Annotations.has(type, SCHEMA)).isPresent()
                && outermost.filter(type -> DOCUMENTATION_CLASS.matcher(type.getNameAsString()).matches()).isPresent();
    }

    private boolean isTolerance(SourceFile file, VariableDeclarator variable, FieldDeclaration field) {
        if (!field.isStatic() || !field.isFinal() || !field.isPrivate()) {
            return false;
        }
        String name = variable.getNameAsString();
        String[] parts = WORD_BOUNDARY.split(name);
        if (parts.length == 0 || !Set.of("tolerance", "epsilon").contains(parts[parts.length - 1].toLowerCase(Locale.ROOT))) {
            return false;
        }
        boolean found = false;
        for (SimpleName use : file.nodesOf(SimpleName.class)) {
            if (!use.getIdentifier().equals(name) || !(use.getParentNode().orElse(null) instanceof Expression reference)
                    || !(reference instanceof NameExpr || reference instanceof FieldAccessExpr)) {
                continue;
            }
            if (reference instanceof NameExpr && LocalTypes.findDeclaration(reference).orElse(null) != variable) {
                continue;
            }
            if (!(reference.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || !Set.of("fuzzyEquals", "fuzzyCompare").contains(call.getNameAsString())
                    || call.getArguments().size() != 3 || call.getArgument(2) != reference) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private boolean isQuantity(VariableDeclarator variable, FieldDeclaration field) {
        if (!AMOUNT.equalsIgnoreCase(variable.getNameAsString())
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner.getFieldByName("quantity").isPresent() || owner.getFieldByName("count").isPresent()) {
            return false;
        }
        return owner.getFields().stream().flatMap(member -> member.getVariables().stream())
                .anyMatch(other -> other != variable && other.getNameAsString().equalsIgnoreCase(PRICE));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
