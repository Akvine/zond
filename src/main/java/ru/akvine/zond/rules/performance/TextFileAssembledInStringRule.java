package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.InMemoryFiles;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Текстовый файл (CSV, SQL, XML) копится в StringBuilder или склеивается в одну строку, а затем
 * превращается в массив байт. В памяти в этот момент три копии: накопитель, строка и ее байты.
 */
@Component
public class TextFileAssembledInStringRule extends AbstractRule {
    private static final String GET_BYTES = "getBytes";
    private static final String TO_STRING = "toString";
    private static final String JOIN = "join";
    private static final String STRING = "String";
    private static final String COLLECT = "collect";
    private static final String JOINING = "joining";

    // "\n", System.lineSeparator(), LINE_SEPARATOR: разделитель строк выдает многострочный файл
    private static final Pattern LINE_BREAK =
            Pattern.compile("\\\\n|\\\\r|(?i)lineSeparator|line_?separator|new_?line|line_?break|\\bEOL\\b|CRLF");

    public record FileEvidence(String text, Confidence confidence) {
    }

    @Override
    public String code() {
        return RuleCodes.TEXT_FILE_ASSEMBLED_IN_STRING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет текстовые файлы, которые собираются в StringBuilder или в одну строку"
                + " и затем превращаются в массив байт";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            boolean file = writesTextFile(call);
            if ((!file && (!GET_BYTES.equals(call.getNameAsString()) || call.getScope().isEmpty()))
                    || TestClasses.isInside(call) || CodeContexts.isStartup(call)) {
                continue;
            }
            Expression text = origin(file ? call.getArgument(1) : call.getScope().orElseThrow());
            accumulated(text, call).or(() -> joined(text)).ifPresent(found ->
                    violations.add(violation(sourceFile, call.getName(), message(call, file, found))
                            .withConfidence(found.confidence())));
        }
        return violations;
    }

    private boolean writesTextFile(MethodCallExpr call) {
        if (!"writeString".equals(call.getNameAsString()) || call.getArguments().size() < 2) {
            return false;
        }
        return call.getScope().isPresent() ? MethodCalls.isStaticCallOn(call, "java.nio.file.Files")
                : JavaApiTypes.staticOwner(call, "java.nio.file.Files");
    }

    private String message(MethodCallExpr call, boolean file, FileEvidence found) {
        String detail = file ? "перед записью на диск"
                : "и превращается в массив байт. В памяти могут одновременно находиться накопитель, строка и ее байты";
        return "'" + Nodes.text(call) + "': текст файла собран в памяти целиком (" + found.text() + ") "
                + detail + ". Записывайте строки по мере обработки через BufferedWriter или PrintWriter.";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    // String sql = builder.toString(); ... sql.getBytes() - смотрим, откуда взялась строка
    private Expression origin(Expression scope) {
        Expression value = Nodes.unwrap(scope);
        if (value.isNameExpr()) {
            return LocalTypes.stableLocal(value)
                    .filter(variable -> !InMemoryFiles.isTextBuffer(variable))
                    .flatMap(VariableDeclarator::getInitializer).map(Nodes::unwrap).orElse(value);
        }
        return value;
    }

    private Optional<FileEvidence> accumulated(Expression text, MethodCallExpr usage) {
        Expression bufferRef = text;
        if (text instanceof MethodCallExpr call && TO_STRING.equals(call.getNameAsString())
                && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            bufferRef = Nodes.unwrap(call.getScope().get());
        }
        VariableDeclarator buffer = LocalTypes.stableLocal(bufferRef).filter(InMemoryFiles::isTextBuffer).orElse(null);
        if (buffer == null) {
            return Optional.empty();
        }
        Node method = Nodes.enclosingCallable(buffer).filter(scope -> Nodes.isInside(usage, scope)).orElse(null);
        if (method == null) {
            return Optional.empty();
        }
        List<MethodCallExpr> resets = method.findAll(MethodCallExpr.class, call -> resets(call, buffer));
        return InMemoryFiles.repeatedWrite(method, buffer, InMemoryFiles.writers(method, buffer.getNameAsString()),
                        write -> Evidence.before(write, text) && !resets(write, buffer)
                                && resets.stream().noneMatch(reset -> discards(write, reset, text)))
                .map(write -> new FileEvidence(
                        "накоплен в '" + buffer.getNameAsString() + "' в цикле по данным", Confidence.PROBABLE));
    }

    private boolean resets(MethodCallExpr call, VariableDeclarator buffer) {
        return "setLength".equals(call.getNameAsString()) && call.getArguments().size() == 1
                && "0".equals(Nodes.unwrap(call.getArgument(0)).toString())
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == buffer;
    }

    private boolean discards(MethodCallExpr write, MethodCallExpr reset, Expression snapshot) {
        if (Evidence.before(write, reset) && Evidence.before(reset, snapshot) && !Branches.isConditionalBefore(reset, snapshot)) {
            return true;
        }
        return Loops.enclosingIteration(write)
                .filter(loop -> Nodes.isInside(reset, loop) && !Branches.isConditionalBefore(reset, write))
                .filter(loop -> Evidence.before(reset, write) || Evidence.before(write, reset))
                .isPresent();
    }

    // String.join("\n", lines), lines.stream().collect(Collectors.joining("\n"))
    private Optional<FileEvidence> joined(Expression text) {
        if (!text.isMethodCallExpr()) {
            return Optional.empty();
        }
        MethodCallExpr call = text.asMethodCallExpr();
        Optional<Expression> separator = Optional.empty();
        if (JOIN.equals(call.getNameAsString()) && call.getArguments().size() == 2 && !call.getArgument(1).isLiteralExpr()
                && call.getScope().filter(scope -> STRING.equals(MethodCalls.receiverName(scope))).isPresent()) {
            separator = Optional.of(call.getArgument(0));
        } else if (COLLECT.equals(call.getNameAsString()) && call.getArguments().size() == 1) {
            separator = Optional.of(Nodes.unwrap(call.getArgument(0)))
                    .filter(Expression::isMethodCallExpr)
                    .map(Expression::asMethodCallExpr)
                    .filter(collector -> JOINING.equals(collector.getNameAsString())
                            && !collector.getArguments().isEmpty())
                    .map(collector -> collector.getArgument(0));
        }
        // Склейка через запятую - это значение; по разделителю строк видно, что собирают файл
        return separator
                .filter(value -> LINE_BREAK.matcher(value.toString()).find())
                .map(value -> new FileEvidence("все строки склеены в одну", Confidence.SUSPICION));
    }
}
