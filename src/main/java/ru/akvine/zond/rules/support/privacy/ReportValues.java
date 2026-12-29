package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ValuePlaceholders;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.CredentialValues.Kind;
import ru.akvine.zond.rules.support.privacy.PersonalData.Category;

/**
 * Локальный словарь для копий значения вне исходного контекста, например в диагностике другого правила.
 * Живёт только во время подготовки отчёта, не хранится в кеше сканирования или в самом результате.
 */
public final class ReportValues {
    private final RedactionDictionary dictionary;

    public ReportValues(ScanContext context) {
        this.dictionary = RedactionDictionary.of(context);
        for (ConfigFile file : context.configFiles()) {
            for (ConfigProperty property : file.properties()) {
                property(property.key(), property.value());
            }
        }
        for (SourceFile source : context.sources()) {
            collect(source);
        }
        for (CredentialContracts.Use use : CredentialContracts.of(context)) {
            if (use.paths().restricted()) {
                CredentialText.alternatives(use.argument().value(), use.paths())
                        .forEach(candidate -> property("password", candidate.text()));
            } else {
                argument(use.argument().value(), 0);
            }
        }
        for (PersonalContracts.Use use : PersonalContracts.of(context)) {
            PersonalSites.literal(use.category(), use.input(), use.paths(), this::personal);
        }
    }

    public void collect(SourceFile source) {
        for (VariableDeclarator variable : source.nodesOf(VariableDeclarator.class)) {
            if (variable.getInitializer().isPresent()) {
                if (CredentialValues.secretKey(variable.getNameAsString()) || CredentialContracts.sensitive(variable)) {
                    argument(variable.getInitializer().get(), 0);
                }
            }
        }
        for (AssignExpr assign : source.nodesOf(AssignExpr.class)) {
            Expression target = Nodes.unwrap(assign.getTarget());
            if (CredentialValues.secretKey(DiagnosticLabels.name(target))
                    || LocalTypes.findDeclaration(target).filter(CredentialContracts::sensitive).isPresent()) {
                argument(assign.getValue(), 0);
            }
        }
        for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
            if (CredentialValues.secretKey(method.getNameAsString()) || DiagnosticSources.annotation(method).secret() != null) {
                for (Expression result : DiagnosticMethods.returns(method)) {
                    argument(result, 0);
                }
            }
        }
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            if (ValuePlaceholders.isValue(annotation)) {
                String input = CredentialInjection.key(annotation);
                boolean secret = CredentialValues.secretKey(CredentialInjection.target(annotation));
                if (secret || CredentialInjection.secretFallback(input, false)) {
                    property("password", input);
                } else {
                    int split = CredentialValues.separator(input);
                    if (split > 2) {
                        property(input.substring(2, split), input.substring(split + 1, input.length() - 1));
                    }
                }
            } else if (CredentialInjection.microProfile(annotation) && CredentialInjection.secretDefault(annotation)) {
                CredentialInjection.attribute(annotation, "defaultValue").ifPresent(expression -> argument(expression, 0));
            }
        }
    }

    public void personal(Category category, String text) {
        if (category == Category.EMAIL) {
            PersonalData.addresses(text, address -> dictionary.remember(text.substring(address.start(), address.end())));
        } else if (PersonalData.literal(category, text)) {
            dictionary.remember(text);
        }
    }

    public void argument(Expression expression, int depth) {
        if (depth > 8) {
            return;
        }
        Expression value = Nodes.unwrap(expression);
        if (value.isConditionalExpr()) {
            argument(value.asConditionalExpr().getThenExpr(), depth + 1);
            argument(value.asConditionalExpr().getElseExpr(), depth + 1);
        } else {
            CredentialText.alternatives(value).forEach(candidate -> property("password", candidate.text()));
        }
    }

    public void property(String key, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        boolean secret = CredentialValues.secretKey(key);
        Category category = PersonalData.named(key);
        if (!secret && category == null) {
            return;
        }
        String text = CredentialValues.unquote(raw.trim());
        for (int i = 0; i < 12; i++) {
            int split = CredentialValues.separator(text);
            if (split < 0) {
                break;
            }
            text = text.substring(split + 1, text.length() - 1).trim();
        }
        if (secret && CredentialValues.classify(key, text) != Kind.ABSENT || PersonalData.literal(category, text)) {
            dictionary.credential(text);
        }
    }

    public String mask(String raw) {
        return dictionary.mask(raw);
    }
}
