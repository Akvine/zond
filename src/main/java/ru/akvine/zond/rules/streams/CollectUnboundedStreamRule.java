package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryAnalysis;
import ru.akvine.zond.rules.support.StreamChains;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@Component
public class CollectUnboundedStreamRule extends AbstractRule {
    private static final String COLLECT = "collect";
    private static final String FILES = "Files";
    private static final String LINES = "lines";
    private static final String READER = "Reader";
    private static final String FIND_ALL = "findAll";

    // Завершающие операции, которые складывают в память весь стрим целиком
    private static final Set<String> MATERIALIZING_OPERATIONS = Set.of("toList", "toArray");
    private static final Set<String> MATERIALIZING_COLLECTORS = Set.of(
            "toList", "toSet", "toCollection", "toUnmodifiableList", "toUnmodifiableSet");

    private static final Set<String> FILES_STREAM_METHODS = Set.of("lines", "walk", "find");
    private static final Set<String> PARALLEL_METHODS = Set.of("parallelStream", "parallel");

    @Override
    public String code() {
        return RuleCodes.COLLECT_UNBOUNDED_STREAM_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет сбор в коллекцию стримов неограниченного размера: файлов, бесконечных"
                + " генераторов, findAll() и параллельных стримов";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr terminal : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!isMaterializing(terminal)) {
                continue;
            }

            List<MethodCallExpr> chain = StreamChains.callsBefore(terminal);
            if (chain.stream().anyMatch(StreamChains::isLimiting)) {
                continue;
            }

            QueryAnalysis.Selection query = QueryAnalysis.of(sourceFile).collectedBy(terminal);
            if (query != null) {
                Violation risk = violation(sourceFile, terminal.getName(), "Результат findAll без ограничения размера"
                        + " повторно собирается в памяти через " + terminal.getNameAsString()
                        + ". Ограничьте исходную выборку или обрабатывайте записи порциями.");
                violations.add(query.describe(risk, terminal.getName(), explainPaths()));
                continue;
            }
            if (chain.stream().anyMatch(link -> FIND_ALL.equals(link.getNameAsString()))) {
                continue;
            }
            chain.stream()
                    .map(this::describeSource)
                    .flatMap(Optional::stream)
                    .findFirst()
                    .ifPresent(source -> violations.add(violation(sourceFile, terminal,
                            "Весь стрим из " + source + " собирается в память через " + terminal.getNameAsString()
                                    + "(...). На большом объёме может не хватить памяти."
                                    + " Ограничьте размер или обрабатывайте элементы по одному.")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.STREAM;
    }

    // stream.toList(), stream.toArray(), stream.collect(Collectors.toList())
    private boolean isMaterializing(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        if (MATERIALIZING_OPERATIONS.contains(call.getNameAsString())) {
            return true;
        }
        return COLLECT.equals(call.getNameAsString())
                && call.getArguments().size() == 1
                && call.getArgument(0).isMethodCallExpr()
                && MATERIALIZING_COLLECTORS.contains(call.getArgument(0).asMethodCallExpr().getNameAsString());
    }

    /**
     * @return описание источника, размер которого заранее неизвестен или не ограничен
     */
    // Читатель узнается по типу, по созданию (new BufferedReader(...), Files.newBufferedReader(...)) либо по имени
    private boolean isReader(Expression scope) {
        Expression value = Nodes.unwrap(scope);
        if (LocalTypes.typeOf(value).isPresent()) {
            return LocalTypes.typeOf(value).filter(type -> type.endsWith(READER)).isPresent();
        }
        String text = value.toString();
        if (value.isObjectCreationExpr()) {
            text = value.asObjectCreationExpr().getType().getNameAsString();
        } else if (value.isMethodCallExpr()) {
            text = value.asMethodCallExpr().getNameAsString();
        }
        return text.toLowerCase(Locale.ROOT).endsWith(READER.toLowerCase(Locale.ROOT));
    }

    private Optional<String> describeSource(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (StreamChains.isInfiniteSource(call)) {
            return Optional.of("бесконечного источника " + call.getScope().get() + "." + name + "(...)");
        }
        if (FILES_STREAM_METHODS.contains(name) && MethodCalls.isCallOn(call, FILES, name)) {
            return Optional.of("Files." + name + "(...)");
        }
        // reader.lines(); text.lines() у строки не считается - она уже целиком в памяти
        if (LINES.equals(name) && call.getArguments().isEmpty() && call.getScope().filter(this::isReader).isPresent()) {
            return Optional.of(call.getScope().get() + ".lines()");
        }
        if (PARALLEL_METHODS.contains(name) && call.getArguments().isEmpty()) {
            return Optional.of("параллельного стрима " + name + "()");
        }
        return Optional.empty();
    }
}
