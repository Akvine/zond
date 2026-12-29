package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.privacy.ForwardedArguments.Hop;
import ru.akvine.zond.rules.support.privacy.JavaCredentialSites.Argument;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** От известного места приёма секрета назад к параметрам обёрток и их однозначным вызовам. */
public final class CredentialContracts {
    public record Use(SourceFile file, Node site, String name, Argument argument, InputPaths paths) {
        @Override
        public String toString() {
            return "Use[credential]";
        }
    }

    public record Positions(List<Use> uses) {
    }

    public static List<Use> of(ScanContext context) {
        return context.indexes().module(Positions.class,
                () -> new Positions(new CredentialContracts(context.sources()).collect())).uses();
    }

    private static final Set<String> TYPES = Set.of("String", "CharSequence", "char[]", "byte[]", "Object");
    private final ConstructorInputs constructors = new ConstructorInputs();
    private final Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
    private final Map<Expression, InputPaths> seen = new IdentityHashMap<>();
    private final List<Use> uses = new ArrayList<>();
    private final List<SourceFile> sources;

    public CredentialContracts(List<SourceFile> sources) {
        this.sources = sources;
        for (SourceFile source : sources) {
            files.put(source.unit(), source);
        }
    }

    public List<Use> collect() {
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                for (Argument argument : JavaCredentialSites.arguments(call)) {
                    accept(source, call, call.getNameAsString(), argument);
                }
            }
            for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
                if (creation.getArguments().isEmpty()) {
                    continue;
                }
                List<Argument> positions = JavaCredentialSites.arguments(creation);
                constructors.visit(creation, (member, value) -> {
                    if (positions.isEmpty() && sensitive(member)) {
                        accept(source, creation, creation.getType().getNameAsString(), new Argument(value, false));
                    }
                });
                for (Argument argument : positions) {
                    accept(source, creation, creation.getType().getNameAsString(), argument);
                }
            }
        }
        // Прямые контракты приоритетнее косвенных. Одна позиция аргумента учитывается только один раз.
        ForwardedArguments caller = new ForwardedArguments(sources, constructors);
        for (Use direct : List.copyOf(uses)) {
            caller.trace(direct.argument().value(), this::forwarded);
        }
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                parameters(method, caller);
                if (DiagnosticSources.annotation(method).secret() != null) {
                    for (Expression value : DiagnosticMethods.returns(method)) {
                        caller.trace(value, this::forwarded);
                    }
                }
            }
            for (ConstructorDeclaration constructor : source.nodesOf(ConstructorDeclaration.class)) {
                parameters(constructor, caller);
            }
            for (VariableDeclarator variable : source.nodesOf(VariableDeclarator.class)) {
                if (variable.getInitializer().isPresent() && sensitive(variable)) {
                    caller.trace(variable.getInitializer().get(), this::forwarded);
                }
            }
            for (AssignExpr assign : source.nodesOf(AssignExpr.class)) {
                if (assign.getOperator() == AssignExpr.Operator.ASSIGN
                        && (CredentialValues.secretKey(DiagnosticLabels.name(assign.getTarget()))
                        || LocalTypes.findDeclaration(assign.getTarget()).filter(CredentialContracts::sensitive).isPresent())) {
                    caller.trace(assign.getValue(), this::forwarded);
                }
            }
        }
        return List.copyOf(uses);
    }

    public void accept(SourceFile file, Node site, String name, Argument argument) {
        accept(file, site, name, argument, List.of());
    }

    public void accept(SourceFile file, Node site, String name, Argument argument, List<Hop> chain) {
        InputPaths paths = seen.get(argument.value());
        if (paths == null) {
            paths = new InputPaths(chain);
            seen.put(argument.value(), paths);
            uses.add(new Use(file, site, name, argument, paths));
        } else {
            paths.include(chain);
        }
    }

    public void forwarded(Expression site, Expression input, List<Hop> chain) {
        SourceFile source = site.findCompilationUnit().map(files::get).orElse(null);
        if (source != null) {
            String name = site instanceof MethodCallExpr call ? call.getNameAsString()
                    : site.asObjectCreationExpr().getType().getNameAsString();
            accept(source, site, name, new Argument(input, false), chain);
        }
    }

    public void parameters(CallableDeclaration<?> target, ForwardedArguments caller) {
        for (Parameter parameter : target.getParameters()) {
            if (sensitive(parameter)) {
                caller.named(parameter, this::forwarded);
            }
        }
    }

    public static boolean sensitive(Node member) {
        if (member instanceof Parameter parameter && !parameter.isVarArgs()
                && TYPES.contains(LocalTypes.typeName(parameter.getType()))) {
            return CredentialValues.secretKey(parameter.getNameAsString())
                    || !parameter.getAnnotations().isEmpty() && DiagnosticSources.annotation(parameter).secret() != null;
        }
        return member instanceof VariableDeclarator field && TYPES.contains(LocalTypes.typeName(field.getType()))
                && (CredentialValues.secretKey(field.getNameAsString()) || DiagnosticSources.annotation(field).secret() != null);
    }
}
