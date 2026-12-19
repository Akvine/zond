package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.expr.LiteralStringValueExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.expr.SimpleName;
import ru.akvine.zond.models.SourceFile;

import java.util.List;

/** Ищет текстовые признаки в проекте, пропуская печать файлов без нужных идентификаторов. */
public final class SourceMarkers {
    private final List<String> markers;
    private final List<String> prefixes;
    private final int shortestPrefix;

    /** Маркер должен начинаться с имени в исходном коде, а не с ключевого слова Java. */
    public SourceMarkers(String... markers) {
        this.markers = List.of(markers);
        // В ofVirtual() и resilience4j.springboot3 знаки пунктуации добавит принтер.
        // Начало до первого разделителя уже есть в одном из узлов дерева.
        prefixes = this.markers.stream().map(SourceMarkers::prefix).toList();
        shortestPrefix = prefixes.stream().mapToInt(String::length).min().orElseThrow();
    }

    public boolean matches(SourceFile source) {
        return mayMatch(source) && markers.stream().anyMatch(source.text()::contains);
    }

    public boolean mayMatch(SourceFile source) {
        if (shortestPrefix == 0) {
            return true;
        }
        for (Node node : source.nodesOf(Node.class)) {
            if (node instanceof SimpleName simple && containsPrefix(simple.getIdentifier())
                    || node instanceof Name name && containsPrefix(name.getIdentifier())
                    || node instanceof MethodReferenceExpr reference && containsPrefix(reference.getIdentifier())
                    || node instanceof LiteralStringValueExpr literal && containsPrefix(literal.getValue())
                    || node instanceof Comment comment && containsPrefix(comment.getContent())) {
                return true;
            }
            // Привязанный к узлу комментарий не входит в список его дочерних узлов.
            Comment attached = node.getComment().orElse(null);
            if (attached != null && containsPrefix(attached.getContent())) {
                return true;
            }
        }
        return false;
    }

    private boolean containsPrefix(String text) {
        if (text.length() >= shortestPrefix) {
            for (String prefix : prefixes) {
                if (text.contains(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String prefix(String marker) {
        int end = 0;
        while (end < marker.length() && Character.isJavaIdentifierPart(marker.charAt(end))) {
            end++;
        }
        return marker.substring(0, end);
    }
}
