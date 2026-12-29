package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation.Step;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.FallbackSelection;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValuePlaceholders;

import java.util.Optional;
import java.util.Set;

/** Разрешаем настройки только в выражениях, которые передаются в позицию учётных данных. */
public final class JavaSettingUses {
    private static final String ASSIGNMENT = "Присваивание значения учётным данным";
    private static final Set<String> PRESERVING = Set.of("toCharArray", "getBytes", "trim", "strip", "toString");
    private static final int MAX_DEPTH = 10;
    private static final int MAX_VISITS = 64;
    private final CredentialLinks links;
    private final OptionalPresence presence = new OptionalPresence();

    public JavaSettingUses(CredentialLinks links) {
        this.links = links;
    }

    public void collect(ScanContext context) {
        for (SourceFile source : context.sources()) {
            if (!ExecutionSources.test(source)) {
                declarations(source);
            }
        }
        for (CredentialContracts.Use use : CredentialContracts.of(context)) {
            if (!ExecutionSources.test(use.file()) && !use.argument().fallback()) {
                consume(use.file(), use.argument().value(), "Передача в параметр учётных данных");
            }
        }
    }

    public void declarations(SourceFile source) {
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            if ((ValuePlaceholders.isValue(annotation) || CredentialInjection.microProfile(annotation))
                    && CredentialValues.secretKey(CredentialInjection.target(annotation))
                    && !TestClasses.isInside(annotation)) {
                injected(annotation, new Step(source.path(), JavaPrivateData.line(annotation),
                        "Внедрение значения в поле или параметр учётных данных", 0));
            }
        }
        for (VariableDeclarator variable : source.nodesOf(VariableDeclarator.class)) {
            if (variable.getInitializer().isPresent() && CredentialValues.secretKey(variable.getNameAsString())) {
                consume(source, variable.getInitializer().get(), ASSIGNMENT);
            }
        }
        for (AssignExpr assign : source.nodesOf(AssignExpr.class)) {
            if (assign.getOperator() == AssignExpr.Operator.ASSIGN
                    && CredentialValues.secretKey(DiagnosticLabels.name(assign.getTarget()))) {
                consume(source, assign.getValue(), ASSIGNMENT);
            }
        }
        for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
            if (method.getParameters().isEmpty() && CredentialValues.secretKey(method.getNameAsString())
                    && !method.getType().isVoidType() && !method.getType().isPrimitiveType()) {
                for (Expression result : DiagnosticMethods.returns(method)) {
                    consume(source, result, "Возврат значения учётных данных");
                }
            }
        }
    }

    public void consume(SourceFile source, Expression input, String action) {
        if (input.isLiteralExpr() || TestClasses.isInside(input) || ConstantValues.isUnreachable(input, source.unit())) {
            return;
        }
        Step destination = new Step(source.path(), JavaPrivateData.line(input), action, 0);
        new Trace(destination).value(input, 0);
    }

    public void injected(AnnotationExpr annotation, Step destination) {
        if (ValuePlaceholders.isValue(annotation)) {
            links.template(CredentialInjection.key(annotation), destination);
        } else if (CredentialInjection.microProfile(annotation)) {
            links.read(CredentialInjection.key(annotation), destination, false);
        }
    }

    public final class Trace {
        private final Step destination;
        private int remaining = MAX_VISITS;

        public Trace(Step destination) {
            this.destination = destination;
        }

        public void value(Expression input, int depth) {
            if (depth >= MAX_DEPTH || --remaining < 0) {
                return;
            }
            Expression value = LocalTypes.initialExpression(input);
            if (value instanceof ConditionalExpr conditional) {
                Optional<Boolean> condition = new ArgumentFacts().condition(conditional.getCondition());
                if (condition.orElse(true)) {
                    value(conditional.getThenExpr(), depth + 1);
                }
                if (!condition.orElse(false)) {
                    value(conditional.getElseExpr(), depth + 1);
                }
            } else if (value.isNameExpr() || value.isFieldAccessExpr()) {
                reference(value, depth + 1);
            } else if (value instanceof MethodCallExpr call) {
                read(call, depth + 1);
            }
        }

        public void reference(Expression value, int depth) {
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            if (declaration == null) {
                return;
            }
            Node owner = declaration;
            String field = "";
            if (declaration instanceof VariableDeclarator variable) {
                if (ConstantDeclarations.stable(variable) && variable.getInitializer().isPresent()) {
                    value(variable.getInitializer().get(), depth);
                }
                if (!(variable.getParentNode().orElse(null) instanceof FieldDeclaration parent)) {
                    return;
                }
                owner = parent;
                field = variable.getNameAsString();
            } else if (declaration instanceof Parameter parameter) {
                if (ConstantValues.isReassigned(parameter)) {
                    return;
                }
                if (parameter.getParentNode().orElse(null) instanceof RecordDeclaration) {
                    field = parameter.getNameAsString();
                }
            }
            if (owner instanceof NodeWithAnnotations<?> annotations) {
                for (AnnotationExpr annotation : annotations.getAnnotations()) {
                    injected(annotation, destination);
                }
            }
            if (!field.isEmpty()) {
                component(DiagnosticMethods.enclosing(owner), field);
            }
        }

        public void read(MethodCallExpr call, int depth) {
            Optional<FallbackSelection> selection = FallbackSelection.of(call, presence);
            if (selection.isPresent()) {
                for (Expression input : selection.get().choices()) {
                    value(input, depth);
                }
                return;
            }
            String key = DiagnosticBindings.readKey(call);
            if (!key.isEmpty()) {
                links.read(key, destination, false);
                return;
            }
            if (!call.getArguments().isEmpty()) {
                return;
            }
            if (PRESERVING.contains(call.getNameAsString()) && call.getScope().isPresent()) {
                value(call.getScope().get(), depth);
                return;
            }
            Optional<MethodDeclaration> target = DiagnosticMethods.target(call);
            if (target.isPresent()) {
                for (Expression result : DiagnosticMethods.returns(target.get())) {
                    if (remaining <= 0) {
                        break;
                    }
                    value(result, depth);
                }
            } else if (call.getScope().isPresent()) {
                component(DiagnosticMethods.owner(call.getScope().get()), DiagnosticLabels.name(call));
            }
        }

        public void component(Optional<TypeDeclaration<?>> type, String field) {
            type.flatMap(DiagnosticBindings::configurationPrefix).ifPresent(prefix ->
                    links.read(DiagnosticBindings.qualified(prefix, field), destination, true));
        }
    }
}
