package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.JavaVersions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

@Component
public class DefaultCharsetRule extends AbstractRule implements ContextRule {
    // JEP 400: с Java 18 кодировка по умолчанию - UTF-8 на любой машине
    private static final int UTF8_BY_DEFAULT_SINCE = 18;
    private static final int LAST_ASCII = 127;
    private static final String GET_BYTES = "getBytes";
    private static final String STRING = "String";
    private static final String BYTE_ARRAY = "byte[]";
    private static final Set<String> CONSOLE_STREAMS = Set.of("System.in", "System.out", "System.err");

    // Классы, которые без явной кодировки берут кодировку операционной системы
    private static final Set<String> CHARSET_DEPENDENT_TYPES =
            Set.of("FileReader", "FileWriter", "InputStreamReader", "OutputStreamWriter");

    // Методы, которые возвращают массив байтов
    private static final Set<String> BYTE_SOURCES = Set.of("readAllBytes", "toByteArray", "getBytes", "getBody", "decode");

    @Override
    public String code() {
        return RuleCodes.DEFAULT_CHARSET_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет преобразование между байтами и текстом без указания кодировки";
    }

    /**
     * Проект, который собирают под Java 18 и новее, запустить на более старой нельзя, а с Java 18 кодировка по
     * умолчанию от машины не зависит: находке не о чем говорить
     */
    @Override
    public List<Violation> checkContext(ScanContext context) {
        JavaVersions versions = JavaVersions.of(context);
        return context.sources().stream()
                .filter(file -> versions.forSource(file.path()).runtime() < UTF8_BY_DEFAULT_SINCE)
                .flatMap(file -> check(file).stream())
                .toList();
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();

        // text.getBytes() именно на строке: у MultipartFile.getBytes() кодировки нет
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (GET_BYTES.equals(call.getNameAsString()) && call.getArguments().isEmpty()
                    && call.getScope().flatMap(LocalTypes::typeOf).filter(STRING::equals).isPresent()
                    && !isAsciiLiteral(call.getScope().get())) {
                violations.add(report(sourceFile, call));
            }
        }

        for (ObjectCreationExpr creation : sourceFile.nodesOf(ObjectCreationExpr.class)) {
            if (dependsOnDefault(creation)) {
                violations.add(report(sourceFile, creation));
            }
        }

        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Для неизменённого локального литерала действует тот же фильтр, что и для "OK".getBytes().
    private boolean isAsciiLiteral(Expression scope) {
        Expression value = Nodes.unwrap(scope);
        if (value instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator local
                && local.getInitializer().filter(Expression::isStringLiteralExpr).isPresent()
                && Nodes.enclosingCallable(local).isPresent()
                && Nodes.enclosingCallable(name).map(ReachingDefinitions::of)
                .flatMap(flow -> flow.definitionsOf(name))
                .filter(definitions -> definitions.size() == 1 && definitions.iterator().next() == local).isPresent()) {
            value = local.getInitializer().orElseThrow();
        }
        return value.isStringLiteralExpr()
                && value.asStringLiteralExpr().asString().chars().allMatch(symbol -> symbol <= LAST_ASCII);
    }

    private Violation report(SourceFile sourceFile, Expression expression) {
        return violation(sourceFile, expression,
                "'" + expression + "' использует кодировку по умолчанию. Если формат данных задан извне,"
                        + " укажите его кодировку явно, например StandardCharsets.UTF_8 для UTF-8.");
    }

    // new String(bytes), new FileReader(file), new InputStreamReader(stream)
    private boolean dependsOnDefault(ObjectCreationExpr creation) {
        if (creation.getArguments().size() != 1) {
            return false;
        }
        String type = creation.getType().getNameAsString();
        Expression argument = creation.getArgument(0);
        return STRING.equals(type) && isBytes(argument)
                || CHARSET_DEPENDENT_TYPES.contains(type) && !isConsoleStream(argument);
    }

    /**
     * new InputStreamReader(System.in): у консоли кодировка своя, и это как раз кодировка машины, где запущен
     * код. UTF-8 здесь сломает ввод кириллицы в консоли Windows
     */
    private boolean isConsoleStream(Expression argument) {
        return CONSOLE_STREAMS.contains(Nodes.unwrap(argument).toString());
    }

    // Переменная типа byte[] либо вызов, который возвращает байты
    private boolean isBytes(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        if (value.isMethodCallExpr()) {
            return BYTE_SOURCES.contains(value.asMethodCallExpr().getNameAsString());
        }
        return LocalTypes.typeOf(value).filter(BYTE_ARRAY::equals).isPresent();
    }
}
