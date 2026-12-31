package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.RegexCalls;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Общий индекс непосредственных и межпроцедурных затрат на Pattern. Текст шаблонов в сообщения не попадает. */
public record RegexAnalysis(int release, List<Occurrence> direct, List<Occurrence> delegated) {
    private static final PerSources<RegexAnalysis> CACHE = new PerSources<>();

    public record Occurrence(SourceFile file, Node name, String operation, String method, RegexInput input,
                             RepeatedExecutions.Origin origin, boolean plainText, int others) {
        public String message() {
            String calls = others > 0 ? " и еще " + others + " в этом выражении" : "";
            String context = origin == null ? "при обработке элементов"
                    : "в методе '" + method + "' при обходе из " + origin.place();
            String start = "'" + operation + "(...)'" + calls + " " + context;
            if (input == RegexInput.VARIABLE || input == RegexInput.POSSIBLE) {
                String condition = input == RegexInput.POSSIBLE
                        ? ". Проверьте разделитель. Для сложного регулярного выражения String создаёт Pattern при каждом вызове."
                        : ". Шаблон может компилироваться заново для каждой строки.";
                return start + condition + " Если набор шаблонов повторяется, компилируйте их при загрузке правил"
                        + " и ограничьте число сохраняемых шаблонов.";
            }
            String problem = start + " повторно компилирует регулярное выражение.";
            if (plainText) {
                return problem + " Для этой замены обычного текста достаточно String.replace(...).";
            }
            String storage = input == RegexInput.CONSTANT
                    ? " Для постоянного шаблона можно использовать поле static final."
                    : " Если шаблон не меняется, подготовьте его перед обходом.";
            return problem + storage + " Переиспользуйте результат Pattern.compile(...)"
                    + " через matcher(...) или split(...), сохранив флаги и ограничение разбиения.";
        }
    }

    public static RegexAnalysis of(List<SourceFile> sources, int targetJava) {
        RegexAnalysis cached = CACHE.get(sources, files -> analyze(files, targetJava));
        return cached.release() == targetJava ? cached : analyze(sources, targetJava);
    }

    public static RegexAnalysis analyze(List<SourceFile> sources, int targetJava) {
        CallGraph graph = CallGraph.of(sources);
        RepeatedExecutions executions = new RepeatedExecutions(graph, targetJava);
        List<Occurrence> direct = new ArrayList<>();
        List<Occurrence> delegated = new ArrayList<>();
        for (SourceFile source : sources) {
            Map<Node, List<Occurrence>> groups = new IdentityHashMap<>();
            List<List<Occurrence>> ordered = new ArrayList<>();
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!RegexCalls.candidate(call) || !RepeatedExecutions.active(call) || TestClasses.isFixture(source, call)) {
                    continue;
                }
                boolean repeated = executions.repeated(call);
                RepeatedExecutions.Origin origin = repeated ? null : executions.throughCaller(call).orElse(null);
                if (!repeated && origin == null) {
                    continue;
                }
                RegexInput input = RegexInput.of(call, origin, graph, executions);
                if (input == RegexInput.FAST || input == RegexInput.VARIABLE && call.getNameAsString().equals("compile")
                        && RegexCalls.text(call.getArgument(0)).isEmpty() && RegexRetention.stores(call, origin)) {
                    continue;
                }
                String method = Nodes.invocationOwner(call).filter(MethodDeclaration.class::isInstance)
                        .map(MethodDeclaration.class::cast).map(MethodDeclaration::getNameAsString).orElse("");
                Occurrence found = new Occurrence(source, call.getName(), call.getNameAsString(), method, input,
                        origin, RegexCalls.replacesPlainText(call), 0);
                if (repeated) {
                    direct.add(found);
                } else {
                    Node statement = call.findAncestor(Statement.class).map(Node.class::cast).orElse(call);
                    groups.computeIfAbsent(statement, ignored -> {
                        List<Occurrence> group = new ArrayList<>();
                        ordered.add(group);
                        return group;
                    }).add(found);
                }
            }
            for (List<Occurrence> group : ordered) {
                delegated.add(combine(group));
            }
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                if (RegexCalls.compileReference(reference) && RepeatedExecutions.active(reference)
                        && executions.repeated(reference) && !TestClasses.isFixture(source, reference)
                        && !RegexRetention.stores(reference, null)) {
                    direct.add(new Occurrence(source, reference, "compile", "", RegexInput.VARIABLE, null, false, 0));
                }
            }
        }
        return new RegexAnalysis(targetJava, List.copyOf(direct), List.copyOf(delegated));
    }

    public static Occurrence combine(List<Occurrence> group) {
        Occurrence first = group.getLast();
        if (group.size() == 1) {
            return first;
        }
        boolean plain = group.stream().allMatch(Occurrence::plainText);
        RegexInput input = group.stream().map(Occurrence::input).filter(value -> !value.conditional())
                .findFirst().orElse(first.input());
        return new Occurrence(first.file(), first.name(), first.operation(), first.method(), input,
                first.origin(), plain, group.size() - 1);
    }
}
