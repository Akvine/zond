package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.comments.Comment;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class CommentedOutCodeRule extends SyntaxRule {
    private static final Pattern COMMENT_PREFIX = Pattern.compile("^\\s*\\*?\\s*");
    // Объявление члена класса: начинается с модификатора доступа
    private static final Pattern MEMBER_DECLARATION = Pattern.compile("^\\s*(private|public|protected)\\s+\\S.*$");
    // Оператор целиком: начинается как код и заканчивается точкой с запятой
    private static final Pattern STATEMENT = Pattern.compile(
            "^(return\\b|throw\\s+new\\b|(private|public|protected|final|static)\\s"
                    + "|[A-Za-z_][\\w.<>\\[\\], ]*\\s+[a-z_]\\w*\\s*=[^=]"
                    + "|[a-z_][\\w.]*\\s*=[^=]"
                    + "|[A-Za-z_][\\w.]*\\(.*\\)).*;$");

    private static final Pattern METHOD_BOUNDARY = Pattern.compile(
            "^(?:@(Test|Bean|Override)\\b|(?:public|private|protected|void)\\s+[^=;()]*\\w\\s*\\().*");

    // Заголовок блока: if (...) {, } else {, } catch (...) {
    private static final Pattern BLOCK_HEADER = Pattern.compile(
            "^(\\}\\s*)?(if|for|while|try|else|switch|do|catch|finally)\\b.*\\{$");

    // Пояснение с примером кода (// x == null либо this.x == null, // if (false) { ... }) - это не забытый код
    private static final Pattern PROSE = Pattern.compile(".*(\\p{IsCyrillic}|\\.\\.\\.).*");

    @Override
    public String code() {
        return RuleCodes.COMMENTED_OUT_CODE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет закомментированный код";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Comment> comments = sourceFile.unit().getAllComments().stream()
                .filter(comment -> !comment.isJavadocComment())
                .sorted(Comparator.comparingInt(this::line))
                .toList();

        List<Violation> violations = new ArrayList<>();
        Comment first = null;
        Comment previous = null;
        for (Comment comment : comments) {
            if (previous != null && !continuesFragment(previous, comment)) {
                if (first != null) {
                    violations.add(report(sourceFile, first, previous));
                    first = null;
                }
            }
            if (first == null && looksLikeCode(comment) && !isIllustration(comment)) {
                first = comment;
            }
            previous = comment;
        }
        if (first != null) {
            violations.add(report(sourceFile, first, previous));
        }
        return violations;
    }

    private boolean continuesFragment(Comment previous, Comment next) {
        if (!previous.isLineComment() || !next.isLineComment() || line(next) != line(previous) + 1) {
            return false;
        }
        String text = next.getContent().trim();
        return !METHOD_BOUNDARY.matcher(text).matches() && (text.isEmpty() || !PROSE.matcher(text).matches()
                || looksLikeCode(next));
    }

    private Violation report(SourceFile file, Comment first, Comment last) {
        int end = last.getEnd().map(position -> position.line).orElse(line(first));
        String range = end > line(first) ? " в строках " + line(first) + "–" + end : "";
        return violation(file, first, "Закомментированный код" + range
                + ". Проверьте, нужен ли фрагмент. Если он устарел, удалите его.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    /**
     * // private static final int THREADS = 100; внутри метода: объявление поля там стоять не могло, значит,
     * это не забытый код, а пример того, что метод разбирает
     */
    private boolean isIllustration(Comment comment) {
        boolean insideBody = comment.getCommentedNode().or(comment::getParentNode)
                .flatMap(anchor -> anchor.findAncestor(CallableDeclaration.class))
                .isPresent();
        return insideBody && comment.getContent().lines().allMatch(line -> MEMBER_DECLARATION.matcher(line).matches());
    }

    // Хотя бы одна строка комментария похожа на код
    private boolean looksLikeCode(Comment comment) {
        return comment.getContent().lines()
                .map(line -> COMMENT_PREFIX.matcher(line).replaceFirst("").trim())
                .filter(line -> !PROSE.matcher(line).matches())
                .anyMatch(line -> STATEMENT.matcher(line).matches() || BLOCK_HEADER.matcher(line).matches());
    }

    private int line(Comment comment) {
        return comment.getBegin().map(position -> position.line).orElse(0);
    }
}
