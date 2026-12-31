package ru.akvine.zond.loaders;

import com.github.javaparser.GeneratedJavaParserConstants;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseException;
import com.github.javaparser.ParseResult;
import com.github.javaparser.Position;
import com.github.javaparser.Problem;
import com.github.javaparser.Token;
import com.github.javaparser.TokenMgrException;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.SimpleName;
import ru.akvine.zond.models.JavaParseDiagnostic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Одна попытка разбора с сохранением позиций. Текст ошибки JavaParser может содержать фрагменты исходника. */
public final class JavaSyntaxRecovery {
    private static final char BACKTICK = '`';
    // JavaParser сохраняет токены для пробелов перед первым объявлением.
    private static final int MAX_PADDING_COLUMNS = 64 * 1024;
    private static final int MAX_RECOVERY_BYTES = 2 * 1024 * 1024;
    // У TokenMgrException нет структурированных координат. При неизвестном формате восстановление запрещено.
    private static final Pattern LEXICAL_POSITION =
            Pattern.compile("^Lexical error at line ([0-9]{1,9}), column ([0-9]{1,9})\\.");

    private JavaSyntaxRecovery() {
    }

    public record Attempt(Optional<CompilationUnit> unit, JavaParseDiagnostic diagnostic) {
    }

    public static Attempt afterFailure(Path file, JavaParser parser, ParseResult<CompilationUnit> parsed)
            throws IOException {
        if (parsed.getProblems().isEmpty()) {
            return failed(file, 0, 0, "Парсер Java не вернул синтаксическое дерево");
        }
        Problem problem = parsed.getProblem(0);
        Throwable cause = problem.getCause().orElse(null);
        if (cause instanceof TokenMgrException) {
            Matcher position = LEXICAL_POSITION.matcher(problem.getMessage());
            if (!position.find()) {
                return failed(file, 0, 0, "Ошибка лексического анализа Java");
            }
            int line = Integer.parseInt(position.group(1));
            int column = Integer.parseInt(position.group(2));
            if (parsed.getProblems().size() == 1 && problem.getMessage().contains("\"" + BACKTICK + "\" (96)")) {
                Optional<CompilationUnit> restored = retryIdentifier(file, parser, line, column);
                if (restored.isPresent()) {
                    return new Attempt(restored, new JavaParseDiagnostic(file, line, column,
                            "Недопустимые в Java обратные кавычки вокруг идентификатора. "
                                    + "Для частичного анализа они заменены пробелами в памяти", true));
                }
                return failed(file, line, column, "Недопустимая обратная кавычка в Java");
            }
            Optional<CompilationUnit> unpadded = retryPadding(file, parser);
            if (unpadded.isPresent()) {
                return new Attempt(unpadded, new JavaParseDiagnostic(file, line, column,
                        "Нулевые байты по краям Java-файла. Для частичного анализа нулевое заполнение "
                                + "исключено в памяти с сохранением позиций кода", true));
            }
            return failed(file, line, column, "Ошибка лексического анализа Java");
        }
        if (cause instanceof ParseException syntax && syntax.currentToken != null && syntax.currentToken.next != null) {
            Token token = syntax.currentToken.next;
            // Названия из грамматики не содержат значений строк и имён из исходного кода.
            String reason = token.kind == GeneratedJavaParserConstants.EOF
                    ? "Неожиданный конец Java-файла" : "Неожиданный токен Java " + tokenName(token.kind);
            if (syntax.expectedTokenSequences != null && syntax.expectedTokenSequences.length == 1
                    && syntax.expectedTokenSequences[0].length > 0) {
                reason += ", ожидался " + tokenName(syntax.expectedTokenSequences[0][0]);
            }
            if (Files.size(file) <= MAX_RECOVERY_BYTES) {
                Optional<Attempt> partial = StatementRecovery.recover(file, parsed, syntax.currentToken, reason);
                if (partial.isPresent()) {
                    return partial.get();
                }
            }
            return failed(file, token.beginLine, token.beginColumn, reason);
        }
        Optional<Position> position = problem.getLocation()
                .flatMap(location -> location.getBegin().getRange())
                .map(range -> range.begin);
        return failed(file, position.map(p -> p.line).orElse(0), position.map(p -> p.column).orElse(0),
                "Ошибка разбора Java, число замечаний парсера — " + parsed.getProblems().size());
    }

    public static JavaParseDiagnostic failure(Path file, Throwable failure) {
        String message = failure instanceof IOException ? "Ошибка чтения Java-файла" : "Ошибка обработки Java-файла";
        return new JavaParseDiagnostic(file, 0, 0, message + " (" + failure.getClass().getSimpleName() + ")", false);
    }

    private static Attempt failed(Path file, int line, int column, String reason) {
        return new Attempt(Optional.empty(), new JavaParseDiagnostic(file, line, column, reason, false));
    }

    private static String tokenName(int kind) {
        String[] names = GeneratedJavaParserConstants.tokenImage;
        return kind >= 0 && kind < names.length ? names[kind] : "<UNKNOWN>";
    }

    private static Optional<CompilationUnit> retryIdentifier(Path file, JavaParser parser, int line, int column)
            throws IOException {
        if (line < 1 || column < 1 || parser.getParserConfiguration().getTabSize() != 1
                || Files.size(file) > MAX_RECOVERY_BYTES) {
            return Optional.empty();
        }
        String source = Files.readString(file, StandardCharsets.UTF_8);
        if (source.contains("\\u") || source.startsWith("\uFEFF")) {
            return Optional.empty();
        }
        // Начинаем строго с позиции отказа лексера. Обратные кавычки в комментариях, строках,
        // символах и текстовых блоках лексер принимает и они остаются без изменений.
        int open = offset(source, line, column);
        if (open < 0 || source.charAt(open) != BACKTICK || open + 1 >= source.length()
                || !Character.isJavaIdentifierStart(source.codePointAt(open + 1))) {
            return Optional.empty();
        }
        int close = open + 1;
        while (close < source.length() && Character.isJavaIdentifierPart(source.codePointAt(close))) {
            close += Character.charCount(source.codePointAt(close));
        }
        if (close == source.length() || source.charAt(close) != BACKTICK
                || open > 0 && Character.isJavaIdentifierPart(source.codePointBefore(open))
                || close + 1 < source.length() && Character.isJavaIdentifierPart(source.codePointAt(close + 1))) {
            return Optional.empty();
        }

        char[] copy = source.toCharArray();
        copy[open] = ' ';
        copy[close] = ' ';
        ParseResult<CompilationUnit> retry = UnnamedBindings.accept(parser.parse(new String(copy)));
        if (!retry.isSuccessful()) {
            return Optional.empty();
        }
        CompilationUnit unit = retry.getResult().orElseThrow();
        String identifier = source.substring(open + 1, close);
        boolean verified = unit.findFirst(SimpleName.class, name -> name.getIdentifier().equals(identifier)
                && name.getBegin().filter(start -> start.line == line && start.column == column + 1).isPresent())
                .isPresent();
        return verified ? Optional.of(unit.setStorage(file, StandardCharsets.UTF_8)) : Optional.empty();
    }

    // Оставляем исходные координаты первой строки, но не передаём лексеру
    // потенциально большой хвост пустого заполнения. Нули внутри текста не трогаем.
    private static Optional<CompilationUnit> retryPadding(Path file, JavaParser parser) throws IOException {
        if (Files.size(file) > MAX_RECOVERY_BYTES) {
            return Optional.empty();
        }
        String source = Files.readString(file, StandardCharsets.UTF_8);
        int start = 0;
        int end = source.length();
        while (start < end && source.charAt(start) == '\0') {
            start++;
        }
        while (end > start && source.charAt(end - 1) == '\0') {
            end--;
        }
        if (start == end || start == 0 && end == source.length() || start > MAX_PADDING_COLUMNS) {
            return Optional.empty();
        }
        String content = source.substring(start, end);
        if (content.indexOf('\0') >= 0 || content.isBlank()) {
            return Optional.empty();
        }
        ParseResult<CompilationUnit> retry = UnnamedBindings.accept(parser.parse(" ".repeat(start) + content));
        if (!retry.isSuccessful()) {
            return Optional.empty();
        }
        boolean mostlyPadding = source.length() - content.length() > content.length();
        return retry.getResult().filter(unit -> plausibleSource(unit, mostlyPadding))
                .map(unit -> unit.setStorage(file, StandardCharsets.UTF_8));
    }

    private static boolean plausibleSource(CompilationUnit unit, boolean mostlyPadding) {
        if (unit.getModule().isPresent()) {
            return true;
        }
        if (unit.getTypes().isEmpty()) {
            return false;
        }
        // Короткое пустое объявление в массе нулей возможно и внутри двоичного файла.
        // Для такого входа нужны дополнительные признаки связного исходного кода.
        if (!mostlyPadding || unit.getPackageDeclaration().isPresent() || !unit.getImports().isEmpty()) {
            return true;
        }
        return unit.getTypes().stream().anyMatch(type -> !type.getMembers().isEmpty()
                || type.isRecordDeclaration() && !type.asRecordDeclaration().getParameters().isEmpty()
                || type.isEnumDeclaration() && !type.asEnumDeclaration().getEntries().isEmpty());
    }

    private static int offset(String source, int line, int column) {
        int start = 0;
        int currentLine = 1;
        while (currentLine < line && start < source.length()) {
            char current = source.charAt(start++);
            if (current == '\r') {
                if (start < source.length() && source.charAt(start) == '\n') {
                    start++;
                }
                currentLine++;
            } else if (current == '\n') {
                currentLine++;
            }
        }
        return currentLine == line && column <= source.length() - start ? start + column - 1 : -1;
    }
}
