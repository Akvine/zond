package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import com.github.javaparser.printer.configuration.DefaultConfigurationOption;
import com.github.javaparser.printer.configuration.DefaultPrinterConfiguration;
import lombok.experimental.UtilityClass;

import java.util.Optional;

@UtilityClass
public class Nodes {
    /** Последовательные стадии fluent API относятся к одной операции, аргументы остаются независимыми. */
    public Node outerCall(Node site) {
        Node current = site;
        while (current.getParentNode().orElse(null) instanceof MethodCallExpr parent
                && parent.getScope().orElse(null) == current) {
            current = parent;
        }
        return current;
    }

    // Печать без комментариев. Копию узла ради этого не делаем: копирование читает данные узлов, а их
    // в это же время пополняют другие потоки (кеш типов) - и сканирование срывалось с ошибкой
    private final static DefaultPrettyPrinter PLAIN_PRINTER = new DefaultPrettyPrinter(new DefaultPrinterConfiguration()
            .removeOption(new DefaultConfigurationOption(DefaultPrinterConfiguration.ConfigOption.PRINT_COMMENTS))
            .removeOption(new DefaultConfigurationOption(DefaultPrinterConfiguration.ConfigOption.PRINT_JAVADOC)));

    // ((x)) -> x
    public Expression unwrap(Expression expression) {
        Expression current = expression;
        while (current.isEnclosedExpr()) {
            current = current.asEnclosedExpr().getInner();
        }
        return current;
    }

    /**
     * @return текст узла без комментариев - для сравнения двух фрагментов кода
     */
    public String text(Node node) {
        return PLAIN_PRINTER.print(node);
    }

    /**
     * @return метод, конструктор или блок инициализации, в котором находится узел
     */
    public Optional<Node> enclosingCallable(Node node) {
        return scope(node, false);
    }

    /** В инициализаторе поля тоже могут быть лямбды с параметрами и локальными переменными. */
    public static Optional<Node> localBindingScope(Node node) {
        return scope(node, true);
    }

    private static Optional<Node> scope(Node node, boolean includeFields) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof MethodDeclaration
                    || current instanceof ConstructorDeclaration
                    || current instanceof InitializerDeclaration
                    || includeFields && current instanceof FieldDeclaration) {
                return Optional.of(current);
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    /**
     * @return true, если узел лежит внутри ancestor. То же, что ancestor.isAncestorOf(node), но поиск идет вверх
     * по родителям узла, а не обходом всего поддерева предка: на больших методах и классах это быстрее на порядки
     */
    public boolean isInside(Node node, Node ancestor) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current == ancestor) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    /**
     * @return true, если между узлом и границей есть лямбда, анонимный или локальный класс:
     * return / throw внутри них относятся уже к другой функции
     */
    public boolean isInNestedScope(Node node, Node boundary) {
        Node current = node.getParentNode().orElse(null);
        while (current != null && current != boundary) {
            if (current instanceof LambdaExpr || current instanceof BodyDeclaration<?>) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    /**
     * @return ближайший цикл, в теле которого находится узел, в пределах текущего метода
     */
    public Optional<Node> enclosingLoop(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null && !(current instanceof BodyDeclaration<?>) && !(current instanceof LambdaExpr)) {
            if (isLoop(current)) {
                return Optional.of(current);
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    public boolean isLoop(Node node) {
        return node instanceof ForStmt || node instanceof ForEachStmt
                || node instanceof WhileStmt || node instanceof DoStmt;
    }
}
