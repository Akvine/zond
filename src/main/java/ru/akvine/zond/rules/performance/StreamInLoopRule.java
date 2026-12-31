package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.KeyLookups;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LookupCallers;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class StreamInLoopRule extends RepeatedSearchRule {
    private static final Set<String> STREAM_METHODS = Set.of("stream", "parallelStream", "of");

    @Override
    public String code() {
        return RuleCodes.STREAM_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный обход одних данных в цикле, обработчике или вызываемом методе";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> violations = new ArrayList<>();
        MembershipSources inputs = inputs(sources);
        Set<Node> directSearches = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MapIterationScan.Visit visit : MapIterationScan.analyze(sources, targetJava())) {
            if (visit.search() != null) {
                directSearches.add(visit.site());
            }
        }
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!STREAM_METHODS.contains(call.getNameAsString()) || directSearches.contains(call.getName())) {
                    continue;
                }
                MembershipSources.Origin origin = origin(call, inputs);
                if (origin == null || LazyPipeline.unconsumed(call, true, 24)
                        || LazyPipeline.insideDormantCallback(call)) {
                    continue;
                }
                MembershipSources.Repeated match = inputs.repeated(call, origin, candidate ->
                        !isOverEnumConstants(candidate.loop()) && !StreamTraversal.isBounded(call, targetJava(), candidate));
                if (match == null || moreSpecific(call, match, sources)) {
                    continue;
                }
                String label = name(origin.declaration());
                Violation risk = violation(source, call.getName(),
                        "Повторный обход данных из '" + label + "' может потребовать O(N×M) операций."
                                + " Вынесите общий результат за цикл или подготовьте индекс Map / Set.");
                violations.add(MembershipTrace.explain(risk, inputs, match, explainPaths(),
                        "источник данных", "вызов метода обхода", "повторное чтение потока"));
            }
        }
        return violations;
    }

    public static MembershipSources.Origin origin(MethodCallExpr call, MembershipSources inputs) {
        int arguments = call.getArguments().size();
        if (arguments == 0 && !call.getNameAsString().equals("of") && call.getScope().isPresent()) {
            return inputs.expression(call.getScope().orElseThrow(), MembershipSources.Access.TRAVERSAL, call, 0);
        }
        if (arguments == 1 && call.getNameAsString().equals("of") && LibrarySymbols.on(call, "java.util.stream.Stream")) {
            String type = LocalTypes.typeOf(call.getArgument(0)).orElse("");
            if (type.endsWith("[]") && !primitiveArray(type)) {
                return inputs.expression(call.getArgument(0), MembershipSources.Access.ARRAY, call, 0);
            }
        }
        if ((arguments == 1 || arguments == 3) && call.getNameAsString().equals("stream")
                && LibrarySymbols.on(call, "java.util.Arrays")) {
            if (arguments == 3) {
                long first = IterationBounds.nonNegative(call.getArgument(1));
                long last = IterationBounds.nonNegative(call.getArgument(2));
                if (first >= 0 && IterationBounds.isSmallBound(last - first)) {
                    return null;
                }
            }
            MembershipSources.Origin array = inputs.expression(call.getArgument(0), MembershipSources.Access.ARRAY, call, 0);
            if (array != null && !DisjointSlices.once(call, call, array.declaration())) {
                return array;
            }
        }
        return null;
    }

    public static boolean primitiveArray(String type) {
        return switch (type) {
            case "boolean[]", "byte[]", "short[]", "int[]", "long[]", "float[]", "double[]", "char[]" -> true;
            default -> false;
        };
    }

    public boolean moreSpecific(MethodCallExpr stream, MembershipSources.Repeated match, List<SourceFile> sources) {
        if (match.path().isEmpty() && AggregateRecomputedInLoopRule.reportsSlice(stream)) {
            return true;
        }
        KeyLookups.Lookup lookup = KeyLookups.ofStream(stream).orElse(null);
        if (lookup == null) {
            return false;
        }
        if (KeyLookups.isRepeated(lookup, targetJava())) {
            return true;
        }
        if (match.path().isEmpty()) {
            return false;
        }
        Expression call = match.path().getFirst();
        return LookupCallers.summarize(lookup)
                .stream().flatMap(summary -> LookupCallers.find(CallGraph.invocations(sources), summary, 3, targetJava()).stream())
                .anyMatch(repetition -> repetition.site() == call);
    }

    public static String name(Node declaration) {
        return declaration instanceof VariableDeclarator variable ? variable.getNameAsString()
                : ((Parameter) declaration).getNameAsString();
    }

    // for (Type type : Type.values()) либо Arrays.stream(Type.values()).collect(toMap(identity(), type -> ...))
    public static boolean isOverEnumConstants(Node iteration) {
        if (iteration instanceof ForEachStmt loop) {
            return enumSource(loop.getIterable());
        }
        Node current = iteration instanceof MethodCallExpr ? iteration : iteration.getParentNode().orElse(null);
        while (current instanceof MethodCallExpr call) {
            if (call.getScope().filter(StreamInLoopRule::enumSource).isPresent()) {
                return true;
            }
            current = call.getParentNode().orElse(null);
        }
        return false;
    }

    public static boolean enumSource(Expression input) {
        Expression value = input;
        for (int step = 0; step < 16; step++) {
            if (!(LocalTypes.initialExpression(value) instanceof MethodCallExpr call)) {
                break;
            }
            String name = call.getNameAsString();
            if (name.equals("getEnumConstants") || name.equals("allOf") && LibrarySymbols.on(call, "java.util.EnumSet")) {
                return true;
            }
            if (name.equals("values") && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                Expression receiver = call.getScope().orElseThrow();
                String owner = MethodCalls.receiverName(receiver);
                return !owner.isEmpty() && Character.isUpperCase(owner.charAt(0))
                        && LocalTypes.findDeclaration(receiver).isEmpty();
            }
            if (name.equals("stream") && call.getArguments().size() == 1 && LibrarySymbols.on(call, "java.util.Arrays")) {
                value = call.getArgument(0);
            } else if ((name.equals("stream") || name.equals("parallelStream")
                    || TraversalSource.stage(name)) && call.getScope().isPresent() && !name.startsWith("flatMap")
                    && !name.startsWith("mapMulti")) {
                value = call.getScope().orElseThrow();
            } else {
                break;
            }
        }
        return false;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
