package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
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

    /** Оставляет имена звеньев цепочки вызовов, но ни SQL, ни URL, ни аргументы в отчет не переносит. */
    public static String receiverLabel(Expression receiver) {
        return receiverLabel(receiver, 8);
    }

    public static String receiverLabel(Expression receiver, int remaining) {
        if (remaining <= 0) {
            return "...";
        }
        Expression scope = unwrap(receiver);
        if (scope.isNameExpr() || scope.isThisExpr() || scope.isSuperExpr() || scope.isTypeExpr()) {
            return text(scope);
        }
        if (scope.isFieldAccessExpr()) {
            return receiverLabel(scope.asFieldAccessExpr().getScope(), remaining - 1) + "."
                    + scope.asFieldAccessExpr().getNameAsString();
        }
        if (scope instanceof MethodCallExpr call) {
            String prefix = call.getScope().map(inner -> receiverLabel(inner, remaining - 1) + ".").orElse("");
            return prefix + call.getNameAsString() + (call.getArguments().isEmpty() ? "()" : "(...)");
        }
        return "...";
    }

    public static String referenceLabel(MethodReferenceExpr reference) {
        return receiverLabel(reference.getScope()) + "::" + reference.getIdentifier();
    }

    /**
     * @return метод, конструктор или блок инициализации, в котором находится узел
     */
    public Optional<Node> enclosingCallable(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof MethodDeclaration
                    || current instanceof ConstructorDeclaration
                    || current instanceof InitializerDeclaration
                    || current instanceof CompactConstructorDeclaration) {
                return Optional.of(current);
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    /** Ближайшее исполняемое объявление, включая конструктор record и аргументы константы enum. */
    public static Optional<Node> invocationOwner(Node site) {
        for (Node node = site.getParentNode().orElse(null); node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof MethodDeclaration || node instanceof ConstructorDeclaration
                    || node instanceof CompactConstructorDeclaration || node instanceof InitializerDeclaration
                    || node instanceof FieldDeclaration || node instanceof EnumConstantDeclaration) {
                return Optional.of(node);
            }
        }
        return Optional.empty();
    }

    /** В инициализаторе поля тоже могут быть лямбды с параметрами и локальными переменными. */
    public static Optional<Node> localBindingScope(Node node) {
        return invocationOwner(node);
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
