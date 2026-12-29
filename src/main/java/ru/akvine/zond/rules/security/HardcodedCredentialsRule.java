package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Secrets;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValuePlaceholders;
import ru.akvine.zond.rules.support.privacy.CredentialInjection;
import ru.akvine.zond.rules.support.privacy.CredentialValues;
import ru.akvine.zond.rules.support.privacy.CredentialText;
import ru.akvine.zond.rules.support.privacy.CredentialContracts;
import ru.akvine.zond.rules.support.privacy.RedactionDictionary;
import ru.akvine.zond.rules.support.privacy.DiagnosticMethods;
import ru.akvine.zond.rules.support.privacy.DiagnosticSources;
import ru.akvine.zond.rules.support.privacy.InputPaths;
import ru.akvine.zond.rules.support.privacy.CredentialValues.Kind;
import ru.akvine.zond.rules.support.privacy.JavaCredentialSites;
import ru.akvine.zond.rules.support.privacy.JavaCredentialSites.Argument;
import ru.akvine.zond.rules.support.BranchConditions;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class HardcodedCredentialsRule extends AbstractRule implements ProjectRule, ContextRule {
    private static final Set<String> DEFAULT_READS = Set.of("getOrDefault", "getProperty");
    private static final Pattern PASSPHRASE = Pattern.compile("(?s)(?=.*\\p{L})(?=.*\\d).{6,}");
    private static final Pattern AUTH_SCHEME = Pattern.compile("(?i)^(basic|bearer|token)\\s+\\S+$");
    private static final int MAX_BRANCHES = 8;

    public record Evidence(boolean nameLike, boolean fallback, boolean definite) {
    }

    @Override
    public String code() {
        return RuleCodes.HARDCODED_CREDENTIALS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет пароли и токены в значениях переменных, аргументах API и запасных значениях настроек Java";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkProject(List.of(sourceFile));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        return inspectProject(context.sources(), RedactionDictionary.of(context), CredentialContracts.of(context));
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        return inspectProject(sources, null, new CredentialContracts(sources).collect());
    }

    public List<Violation> inspectProject(List<SourceFile> sources, RedactionDictionary dictionary,
                                          List<CredentialContracts.Use> uses) {
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sources) {
            declarations(source, violations, dictionary);
        }
        for (CredentialContracts.Use use : uses) {
            int before = violations.size();
            checkArgument(use.file(), use.site(), use.name(), use.argument(), violations, use.paths());
            if (dictionary != null && violations.size() > before) {
                if (use.paths().restricted()) {
                    CredentialText.alternatives(use.argument().value(), use.paths())
                            .forEach(candidate -> dictionary.credential(candidate.text()));
                } else {
                    protect(dictionary, use.argument().value(), MAX_BRANCHES);
                }
            }
        }
        return violations;
    }

    public void protect(RedactionDictionary dictionary, Expression expression, int depth) {
        if (depth <= 0) {
            return;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof ConditionalExpr choice) {
            protect(dictionary, choice.getThenExpr(), depth - 1);
            protect(dictionary, choice.getElseExpr(), depth - 1);
        } else {
            CredentialText.alternatives(value).forEach(candidate -> dictionary.credential(candidate.text()));
        }
    }

    public void declarations(SourceFile sourceFile, List<Violation> violations, RedactionDictionary dictionary) {
        for (VariableDeclarator variable : sourceFile.nodesOf(VariableDeclarator.class)) {
            String name = variable.getNameAsString();
            if (variable.getInitializer().isPresent() && (CredentialValues.secretKey(name)
                    || CredentialContracts.sensitive(variable))) {
                checkBinding(sourceFile, variable, name, variable.getInitializer().get(), violations);
            }
        }
        for (AssignExpr assign : sourceFile.nodesOf(AssignExpr.class)) {
            if (assign.getOperator() == AssignExpr.Operator.ASSIGN) {
                targetName(assign.getTarget()).filter(name -> CredentialValues.secretKey(name)
                                || LocalTypes.findDeclaration(assign.getTarget()).filter(CredentialContracts::sensitive).isPresent())
                        .ifPresent(name -> checkBinding(sourceFile, assign, name, assign.getValue(), violations));
            }
        }
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            String name = method.getNameAsString();
            if ((method.getParameters().isEmpty() && CredentialValues.secretKey(name)
                    || DiagnosticSources.annotation(method).secret() != null) && (method.getType().isArrayType() || method.getType().isClassOrInterfaceType())) {
                for (Expression result : DiagnosticMethods.returns(method)) {
                    checkBinding(sourceFile, result, name, result, violations);
                    if (dictionary != null) {
                        protect(dictionary, result, MAX_BRANCHES);
                    }
                }
            }
        }
        for (AnnotationExpr annotation : sourceFile.nodesOf(AnnotationExpr.class)) {
            if (ValuePlaceholders.isValue(annotation)) {
                String name = CredentialInjection.target(annotation);
                String text = CredentialInjection.key(annotation);
                boolean secret = CredentialValues.secretKey(name);
                if (CredentialInjection.secretFallback(text, secret)) {
                    report(sourceFile, annotation, "@Value", new Evidence(false, true, false), violations);
                } else if (secret && !text.startsWith("${") && !text.startsWith("#{")) {
                    CredentialInjection.attribute(annotation, "value").ifPresent(input ->
                            checkBinding(sourceFile, annotation, name, input, violations));
                }
            } else if (CredentialInjection.microProfile(annotation) && CredentialInjection.secretDefault(annotation)) {
                CredentialInjection.attribute(annotation, "defaultValue").ifPresent(expression ->
                        checkArgument(sourceFile, annotation, "@ConfigProperty",
                                new Argument(expression, false, true, false), violations));
            }
        }
    }

    public void checkBinding(SourceFile file, Node site, String name, Expression input, List<Violation> violations) {
        Expression value = Nodes.unwrap(input);
        if (value instanceof MethodCallExpr call && DEFAULT_READS.contains(call.getNameAsString())
                && call.getArguments().size() == 2) {
            Expression stored = JavaCredentialSites.existingEntry(call);
            if (stored != null) {
                if (JavaCredentialSites.text(call.getArgument(0)).filter(CredentialValues::secretKey).isEmpty()) {
                    inspect(stored, name, false, false, MAX_BRANCHES)
                            .ifPresent(evidence -> report(file, site, name, evidence, violations));
                }
            } else if (JavaCredentialSites.argument(call).isEmpty()) {
                Expression alternative = call.getArgument(call.getArguments().size() - 1);
                checkArgument(file, site, name, new Argument(alternative, false, true, false), violations);
            }
            return;
        }
        inspect(value, name, false, false, MAX_BRANCHES)
                .ifPresent(evidence -> report(file, site, name, evidence, violations));
    }

    public void checkArgument(SourceFile file, Node site, String name, Argument use, List<Violation> violations) {
        checkArgument(file, site, name, use, violations, null);
    }

    public void checkArgument(SourceFile file, Node site, String name, Argument use, List<Violation> violations,
                              InputPaths paths) {
        inspect(use.value(), name, true, use.authorization(), MAX_BRANCHES, paths).ifPresent(evidence -> {
            boolean fallback = use.fallback() || evidence.fallback();
            report(file, site, name + "(...)", new Evidence(false, fallback, use.definite() && !fallback), violations);
        });
    }

    public Optional<Evidence> inspect(Expression expression, String name, boolean direct, boolean authorization, int depth) {
        return inspect(expression, name, direct, authorization, depth, null);
    }

    public Optional<Evidence> inspect(Expression expression, String name, boolean direct, boolean authorization,
                                      int depth, InputPaths paths) {
        if (depth <= 0) {
            return Optional.empty();
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof ConditionalExpr choice && (paths == null || !paths.restricted())) {
            Optional<Boolean> condition = BranchConditions.known(choice);
            if (condition.isPresent()) {
                return inspect(condition.get() ? choice.getThenExpr() : choice.getElseExpr(),
                        name, direct, authorization, depth - 1);
            }
            return inspect(choice.getThenExpr(), name, direct, authorization, depth - 1)
                    .or(() -> inspect(choice.getElseExpr(), name, direct, authorization, depth - 1))
                    .map(branch -> new Evidence(branch.nameLike(), true, false));
        }
        // Одно объявление константы с секретным именем может иметь десятки мест использования.
        if ((value.isNameExpr() || value.isFieldAccessExpr()) && ConstantDeclarations.variable(value)
                .filter(variable -> CredentialValues.secretKey(variable.getNameAsString()))
                .filter(variable -> variable.findCompilationUnit().orElse(null) == value.findCompilationUnit().orElse(null))
                .isPresent()) {
            return Optional.empty();
        }
        for (CredentialText.Constant candidate : CredentialText.alternatives(value, paths)) {
            Optional<Evidence> evidence = evidence(candidate, name, direct, authorization);
            if (evidence.isPresent()) {
                return evidence;
            }
        }
        return Optional.empty();
    }

    public Optional<Evidence> evidence(CredentialText.Constant constant, String name, boolean direct, boolean authorization) {
        String text = constant.text();
        Kind kind = CredentialValues.classify(name, text);
        if (kind == Kind.ABSENT || authorization && !AUTH_SCHEME.matcher(text).matches()) {
            return Optional.empty();
        }
        boolean fallback = constant.fallback() || text.startsWith("${");
        boolean credential = kind == Kind.FALLBACK || Secrets.isSecretValue(text)
                || PASSPHRASE.matcher(text).matches() && !text.contains("://") && !text.startsWith("/")
                && text.chars().anyMatch(c -> c > 127 || Character.isWhitespace(c))
                || direct && kind == Kind.DEFAULT;
        if (!credential || !direct && CredentialValues.compact(name).contains(CredentialValues.compact(text))) {
            return Optional.empty();
        }
        return Optional.of(new Evidence(!direct && Secrets.isNameLike(text), fallback, false));
    }

    public void report(SourceFile file, Node site, String name, Evidence evidence, List<Violation> violations) {
        if (TestClasses.isInside(site) || ConstantValues.isUnreachable(site, file.unit())) {
            return;
        }
        if (ExecutionSources.test(file)) {
            Violation finding = violation(file, site, "В тестовых исходниках значение '" + name
                    + "' задано строкой. Проверьте, что это фиктивные данные и они не дают доступ к реальному сервису.");
            String lower = name.toLowerCase(Locale.ROOT);
            boolean fixture = lower.endsWith("password") || lower.endsWith("passwd") || lower.endsWith("pwd")
                    || site instanceof MethodCallExpr || site instanceof ObjectCreationExpr;
            violations.add(fixture ? finding.withConfidence(Confidence.SUSPICION) : finding);
            return;
        }
        String risk = evidence.fallback()
                ? "В одной из ветвей или в запасном значении для '" + name + "' используется встроенный секрет."
                : "В коде задано постоянное значение для '" + name + "', похожее на секрет.";
        Violation finding = violation(file, site, risk
                + " Подставляйте рабочее значение из защищённого источника при запуске.");
        if (evidence.definite()) {
            finding = finding.confirmedBySyntax("В позицию учётных данных известного API передана константа.");
        } else if (evidence.nameLike()) {
            finding = finding.withConfidence(Confidence.SUSPICION);
        }
        violations.add(finding);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    public Optional<String> targetName(Expression target) {
        if (target.isNameExpr()) {
            return Optional.of(target.asNameExpr().getNameAsString());
        }
        if (target.isFieldAccessExpr()) {
            return Optional.of(target.asFieldAccessExpr().getNameAsString());
        }
        return Optional.empty();
    }
}
