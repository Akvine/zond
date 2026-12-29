package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.comments.Comment;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Импорту нужен тип из ссылки или сигнатуры в Javadoc. Упоминание в тексте или примере кода ссылкой не является. */
public final class DocumentationImports {
    private static final Pattern REFERENCE = Pattern.compile(
            "@(?:link|linkplain|value|see|exception|throws|uses|provides)\\s++");
    private static final Pattern IDENTIFIER = Pattern.compile("\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+");

    private DocumentationImports() {
    }

    public static void collect(Comment comment, Set<String> missing) {
        if (!comment.isJavadocComment() && !(comment.isLineComment() && comment.getContent().startsWith("/"))) {
            return;
        }
        String text = comment.getContent();
        Matcher tag = REFERENCE.matcher(text);
        Matcher identifier = IDENTIFIER.matcher(text);
        while (tag.find() && !missing.isEmpty()) {
            int offset = tag.end();
            if (identifier.region(offset, text.length()).lookingAt()) {
                missing.remove(identifier.group());
            } else if (offset >= text.length() || text.charAt(offset) != '#') {
                continue;
            }
            int position = offset;
            while (position < text.length() && referencePart(text.charAt(position))) {
                position++;
            }
            if (position < text.length() && text.charAt(position) == '(') {
                arguments(text, position + 1, missing, identifier);
            }
        }
    }

    public static boolean referencePart(char c) {
        return c == '.' || c == '#' || c == '/' || Character.isJavaIdentifierPart(c);
    }

    public static void arguments(String text, int start, Set<String> missing, Matcher identifier) {
        int position = start;
        boolean type = true;
        while (position < text.length()) {
            char c = text.charAt(position);
            if (c == ')' || c == '}' || c == '@') {
                return;
            }
            if (identifier.region(position, text.length()).lookingAt()) {
                if (type) {
                    missing.remove(identifier.group());
                }
                type = false;
                position = identifier.end();
            } else {
                if (c == ',' || c == '<') {
                    type = true;
                }
                position++;
            }
        }
    }
}
