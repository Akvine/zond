package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallGraph.Call;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.JavaCredentialSites.Argument;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** От известного места приёма секрета назад к параметрам обёрток и их однозначным вызовам. */
public final class CredentialContracts {
    public record Use(SourceFile file, Node site, String name, Argument argument) {
    }

    public record Positions(List<Use> uses) {
    }

    public static List<Use> of(ScanContext context) {
        return context.indexes().module(Positions.class,
                () -> new Positions(new CredentialContracts(context.sources()).collect())).uses();
    }

    public record Hop(MethodCallExpr call, MethodDeclaration target, Node use) {
    }

    private static final Set<String> TYPES = Set.of("String", "CharSequence", "char[]", "byte[]", "Object");
    private static final Set<String> GENERATORS = Set.of("AllArgsConstructor", "Value");
    private static final int MAX_DEPTH = 5;
    private static final int MAX_EDGES = 512;
    private final Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
    private final Map<MethodDeclaration, List<Call>> callers = new IdentityHashMap<>();
    private final Set<Expression> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Parameter> traced = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Use> uses = new ArrayList<>();
    private final List<SourceFile> sources;
    private CallGraph.Incoming incoming;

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
                if (positions.isEmpty()) {
                    positions = constructor(creation);
                }
                for (Argument argument : positions) {
                    accept(source, creation, creation.getType().getNameAsString(), argument);
                }
            }
        }
        // Прямые контракты приоритетнее косвенных. Одна позиция аргумента учитывается только один раз.
        for (Use direct : List.copyOf(uses)) {
            new Search().propagate(direct.site(), direct.argument().value(), 0);
        }
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                for (Parameter parameter : method.getParameters()) {
                    if (!traced.contains(parameter) && sensitive(parameter) && method.getBody().isPresent()) {
                        Search search = new Search();
                        for (NameExpr use : method.getBody().get().findAll(NameExpr.class)) {
                            if (use.getNameAsString().equals(parameter.getNameAsString())
                                    && LocalTypes.findDeclaration(use).orElse(null) == parameter) {
                                search.incoming(method, parameter, use, 0);
                            }
                        }
                    }
                }
            }
        }
        return List.copyOf(uses);
    }

    public void accept(SourceFile file, Node site, String name, Argument argument) {
        if (seen.add(argument.value())) {
            uses.add(new Use(file, site, name, argument));
        }
    }

    public static boolean sensitive(Parameter parameter) {
        if (parameter.isVarArgs() || !TYPES.contains(LocalTypes.typeName(parameter.getType()))) {
            return false;
        }
        return CredentialValues.secretKey(parameter.getNameAsString())
                || !parameter.getAnnotations().isEmpty() && DiagnosticSources.annotation(parameter).secret() != null;
    }

    public static List<Argument> constructor(ObjectCreationExpr creation) {
        TypeDeclaration<?> type = DiagnosticMethods.owner(creation).orElse(null);
        if (type == null) {
            return List.of();
        }
        List<Expression> arguments = creation.getArguments();
        List<ConstructorDeclaration> candidates = type.getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == arguments.size()).toList();
        if (candidates.size() > 1) {
            return List.of();
        }
        if (candidates.size() == 1) {
            return positions(candidates.getFirst().getParameters(), arguments);
        }
        if (type instanceof RecordDeclaration record && record.getParameters().size() == arguments.size()) {
            return positions(record.getParameters(), arguments);
        }
        if (!RenderProjection.lombok(type, GENERATORS)) {
            return List.of();
        }
        List<VariableDeclarator> fields = new ArrayList<>();
        for (FieldDeclaration field : type.getFields()) {
            if (!field.isStatic()) {
                field.getVariables().stream().filter(variable -> !field.isFinal() || variable.getInitializer().isEmpty())
                        .forEach(fields::add);
            }
        }
        List<Argument> result = new ArrayList<>();
        if (fields.size() == arguments.size()) {
            for (int i = 0; i < fields.size(); i++) {
                VariableDeclarator field = fields.get(i);
                if (CredentialValues.secretKey(field.getNameAsString())
                        || DiagnosticSources.annotation(field).secret() != null) {
                    result.add(new Argument(arguments.get(i), false));
                }
            }
        }
        return result;
    }

    public static List<Argument> positions(List<Parameter> parameters, List<Expression> arguments) {
        List<Argument> result = new ArrayList<>();
        for (int i = 0; i < parameters.size(); i++) {
            if (sensitive(parameters.get(i))) {
                result.add(new Argument(arguments.get(i), false));
            }
        }
        return result;
    }

    public List<Call> calls(MethodDeclaration target) {
        if (incoming == null) {
            incoming = CallGraph.incoming(sources);
        }
        return callers.computeIfAbsent(target, incoming::uniqueCallsTo);
    }

    public final class Search {
        private final Set<Parameter> path = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<Hop> hops = new ArrayList<>();
        private int remaining = MAX_EDGES;

        public void propagate(Node site, Expression input, int depth) {
            if (depth >= MAX_DEPTH || remaining <= 0) {
                return;
            }
            Expression value = LocalTypes.initialExpression(input);
            if (value.isConditionalExpr()) {
                Expression positive = value.asConditionalExpr().getThenExpr();
                Expression negative = value.asConditionalExpr().getElseExpr();
                propagate(positive, positive, depth + 1);
                propagate(negative, negative, depth + 1);
                return;
            }
            if (value instanceof MethodCallExpr call && call.getScope().isPresent()
                    && (call.getNameAsString().equals("toCharArray") || call.getNameAsString().equals("getBytes"))) {
                value = LocalTypes.initialExpression(call.getScope().get());
            }
            if (!value.isNameExpr() || !(LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter)
                    || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration owner)
                    || ConstantValues.isReassigned(parameter) || ConstantValues.isUnreachable(site, owner)) {
                return;
            }
            traced.add(parameter);
            incoming(owner, parameter, site, depth);
        }

        public void incoming(MethodDeclaration owner, Parameter parameter, Node use, int depth) {
            if (!path.add(parameter)) {
                return;
            }
            int position = owner.getParameters().indexOf(parameter);
            if (position >= 0 && !parameter.isVarArgs()) {
                for (Call call : calls(owner)) {
                    if (remaining-- <= 0) {
                        break;
                    }
                    MethodCallExpr site = call.site();
                    if (site.getArguments().size() <= position) {
                        continue;
                    }
                    Expression input = site.getArgument(position);
                    SourceFile source = site.findCompilationUnit().map(files::get).orElse(null);
                    hops.add(new Hop(site, owner, use));
                    if (source != null && reachable()) {
                        accept(source, site, site.getNameAsString(), new Argument(input, false));
                        propagate(site, input, depth + 1);
                    }
                    hops.removeLast();
                }
            }
            path.remove(parameter);
        }

        public boolean reachable() {
            ArgumentFacts facts = new ArgumentFacts();
            for (int i = hops.size() - 1; i >= 0; i--) {
                Hop hop = hops.get(i);
                facts = facts.invoke(hop.call(), hop.target());
                if (!facts.reachable(hop.use(), hop.target())) {
                    return false;
                }
            }
            return true;
        }
    }
}
