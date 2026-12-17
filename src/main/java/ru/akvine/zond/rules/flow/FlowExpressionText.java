package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;

/**
 * Текст неизменяемых выражений одного запуска интерпретатора. Печать AST в JavaParser создаёт
 * обходчик и буфер на каждый вызов. В циклах и цепочках вызовов один узел нужен многократно.
 * Бюджет ограничивает и число записей, и суммарный размер строк для глубоко вложенных выражений.
 */
public final class FlowExpressionText {
    public static final int MAX_ENTRIES = 64;
    public static final int MAX_CHARACTERS = 4096;

    private final ExpressionValues<Expression, String> rendered = new ExpressionValues<>();
    private int entries;
    private int characters;

    public String render(Expression expression) {
        String known = rendered.get(expression);
        if (known != null) {
            return known;
        }
        String text = expression.toString();
        if (entries < MAX_ENTRIES && text.length() <= MAX_CHARACTERS - characters) {
            rendered.put(expression, text);
            entries++;
            characters += text.length();
        }
        return text;
    }

    /**
     * Статические контракты JDK узнаются по имени или квалифицированному имени класса.
     * Результат вызова вроде builder.build() заведомо не может совпасть с Math или java.lang.Math.
     */
    public String typeName(Expression receiver) {
        if (receiver.isNameExpr() || receiver.isFieldAccessExpr() || receiver.isTypeExpr()) {
            return render(receiver);
        }
        return "";
    }
}
