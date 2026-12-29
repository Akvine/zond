package ru.akvine.zond.rules.support.privacy;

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
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.ForwardedArguments.Hop;
import ru.akvine.zond.rules.support.privacy.PersonalData.Category;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Общие для обнаружения и маскирования позиции значений, включая вызовы обёрток из других файлов. */
public final class PersonalContracts {
    private static final Set<String> TYPES = Set.of("String", "CharSequence", "char[]", "Object",
            "int", "Integer", "long", "Long", "BigInteger", "BigDecimal");

    public record Use(Category category, Expression input, InputPaths paths) {
        @Override
        public String toString() {
            return "Use[category=" + category + "]";
        }
    }

    public record Positions(List<Use> uses) {
    }

    private final ConstructorInputs constructors = new ConstructorInputs();
    private final List<Use> uses = new ArrayList<>();
    private final Map<Category, Map<Expression, InputPaths>> seen = new EnumMap<>(Category.class);

    public static List<Use> of(ScanContext context) {
        return context.indexes().module(Positions.class,
                () -> new Positions(new PersonalContracts().collect(context.sources()))).uses();
    }

    public List<Use> collect(List<SourceFile> sources) {
        for (SourceFile source : sources) {
            direct(source);
        }
        ForwardedArguments caller = new ForwardedArguments(sources, constructors);
        for (Use direct : List.copyOf(uses)) {
            caller.trace(direct.input(), (site, input, chain) -> add(direct.category(), input, chain));
        }
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                parameters(method, caller);
            }
            for (ConstructorDeclaration constructor : source.nodesOf(ConstructorDeclaration.class)) {
                parameters(constructor, caller);
            }
        }
        return List.copyOf(uses);
    }

    public void direct(SourceFile source) {
        for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
            constructors.visit(creation, (member, value) -> add(category(member), value));
        }
        for (VariableDeclarator variable : source.nodesOf(VariableDeclarator.class)) {
            variable.getInitializer().ifPresent(value -> binding(variable, variable.getNameAsString(), value));
        }
        for (AssignExpr assign : source.nodesOf(AssignExpr.class)) {
            if (assign.getOperator() == AssignExpr.Operator.ASSIGN) {
                Expression target = Nodes.unwrap(assign.getTarget());
                binding(LocalTypes.findDeclaration(target).orElse(null), DiagnosticLabels.name(target), assign.getValue());
            }
        }
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            PersonalSites.arguments(call, this::add);
        }
        for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
            Category category = DiagnosticSources.personalCategory(method);
            if (category != null || PersonalData.named(method.getNameAsString()) != null) {
                for (Expression value : DiagnosticMethods.returns(method)) {
                    binding(method, method.getNameAsString(), value);
                }
            }
        }
    }

    public void binding(Node declaration, String name, Expression input) {
        Category category = DiagnosticSources.personalCategory(declaration);
        if (category != null && category != Category.CVV) {
            add(category, input);
        } else {
            PersonalSites.binding(name, input, this::add);
        }
    }

    public void parameters(CallableDeclaration<?> target, ForwardedArguments caller) {
        for (Parameter parameter : target.getParameters()) {
            Category category = category(parameter);
            if (category != null) {
                caller.named(parameter, (site, input, chain) -> add(category, input, chain));
            }
        }
    }

    public static Category category(Node member) {
        String name;
        if (member instanceof Parameter parameter && !parameter.isVarArgs()
                && TYPES.contains(LocalTypes.typeName(parameter.getType()))) {
            name = parameter.getNameAsString();
        } else if (member instanceof VariableDeclarator field && TYPES.contains(LocalTypes.typeName(field.getType()))) {
            name = field.getNameAsString();
        } else {
            return null;
        }
        Category annotated = DiagnosticSources.personalCategory(member);
        Category category = annotated != null ? annotated : PersonalData.named(name);
        return category == Category.CVV ? null : category;
    }

    public void add(Category category, Expression input) {
        add(category, input, List.of());
    }

    public void add(Category category, Expression input, List<Hop> chain) {
        if (category == null) {
            return;
        }
        Expression value = Nodes.unwrap(input);
        Map<Expression, InputPaths> positions = seen.computeIfAbsent(category, ignored -> new IdentityHashMap<>());
        InputPaths paths = positions.get(value);
        if (paths != null) {
            paths.include(chain);
        } else if (Nodes.enclosingCallable(value).filter(owner -> ConstantValues.isUnreachable(value, owner)).isEmpty()) {
            paths = new InputPaths(chain);
            positions.put(value, paths);
            uses.add(new Use(category, value, paths));
        }
    }
}
