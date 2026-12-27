package ru.akvine.zond.rules.support.events;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Проверки объявления и выполнения слушателей событий Spring. */
public final class SpringEventChecks {
    public enum Kind { MISSING, MANY, TRANSACTION, DISABLED, REPEAT, ALIASES, INDEX, INCOMPATIBLE }

    private static final String PLAIN = "EventListener";
    private static final String TRANSACTIONAL = "TransactionalEventListener";
    private static final Set<String> TYPES = Set.of("value", "classes");
    private static final Pattern ROOT_ARGUMENT = Pattern.compile(
            "^\\s*[!(\\s]*#root\\s*\\.\\s*args\\s*\\[\\s*(-?\\d{1,9})\\s*]");
    private static final PerSources<List<Listener>> LISTENERS = new PerSources<>();

    public record Listener(MethodDeclaration method, AnnotationExpr annotation, List<Expression> types,
                           boolean transactional) {
    }

    private SpringEventChecks() {
    }

    public static void inspect(Review scan, Kind kind) {
        for (Listener listener : LISTENERS.get(scan.context().sources(), SpringEventChecks::listeners)) {
            MethodDeclaration method = listener.method();
            int parameters = method.getParameters().size();
            switch (kind) {
                case MISSING -> {
                    if (parameters == 0 && listener.types().isEmpty()) {
                        scan.report(method, "Укажите тип в classes или добавьте параметр события в "
                                + method.getNameAsString() + "().");
                    }
                }
                case MANY -> {
                    if (parameters > 1) {
                        scan.report(method, "Spring передаёт одно событие, а у метода параметров " + parameters
                                + ". Передайте зависимости через конструктор.");
                    }
                }
                case TRANSACTION -> transaction(scan, listener);
                case DISABLED -> {
                    if (!listener.transactional() && disabled(listener.annotation())) {
                        scan.report(listener.annotation(), "Обычный слушатель с defaultExecution=false не выполняется."
                                + " Проверьте, предусмотрена ли собственная фабрика слушателей.");
                    }
                }
                case REPEAT -> republished(scan, listener);
                case ALIASES -> {
                    if (ListenerEventTypes.conflicting(listener.annotation(), scan.classes())) {
                        scan.report(listener.annotation(), "Spring может пропустить регистрацию метода. "
                                + "Оставьте один список типов событий.");
                    }
                }
                case INDEX -> condition(scan, listener);
                case INCOMPATIBLE -> {
                    if (!listener.types().isEmpty() && !ListenerEventTypes.conflicting(listener.annotation(), scan.classes())) {
                        ListenerEventTypes.incompatible(method, listener.types(), scan.classes()).ifPresent(event ->
                                scan.report(method, "Событие " + event + " нельзя передать в параметр "
                                        + method.getParameter(0).getTypeAsString() + ". Разделите обработчики."));
                    }
                }
            }
        }
    }

    private static List<Listener> listeners(List<SourceFile> sources) {
        List<Listener> listeners = new ArrayList<>();
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                if (method.getAnnotations().isEmpty() || method.isAbstract()) {
                    continue;
                }
                for (AnnotationExpr annotation : method.getAnnotations()) {
                    String name = annotation.getName().getIdentifier();
                    boolean transactional = name.equals(TRANSACTIONAL)
                            && AnnotationOrigin.matches(annotation, "org.springframework.transaction.event");
                    if (transactional || name.equals(PLAIN)
                            && AnnotationOrigin.matches(annotation, "org.springframework.context.event")) {
                        List<Expression> types = List.copyOf(AnnotationValues.expressions(annotation, TYPES));
                        listeners.add(new Listener(method, annotation, types, transactional));
                    }
                }
            }
        }
        return List.copyOf(listeners);
    }

    private static boolean disabled(AnnotationExpr listener) {
        return AnnotationValues.expressions(listener, Set.of("defaultExecution")).stream()
                .flatMap(value -> ConstantValues.evaluate(value).stream()).anyMatch(Boolean.FALSE::equals);
    }

    private static void transaction(Review scan, Listener listener) {
        if (!listener.transactional()) {
            return;
        }
        MethodDeclaration method = listener.method();
        Optional<AnnotationExpr> direct = TransactionalAnnotations.find(method);
        Optional<AnnotationExpr> transaction = direct.or(() -> method.findAncestor(ClassOrInterfaceDeclaration.class)
                .flatMap(TransactionalAnnotations::find));
        if (transaction.isEmpty()
                || !AnnotationOrigin.matches(transaction.get(), "org.springframework.transaction.annotation")) {
            return;
        }
        boolean before = AnnotationValues.expressions(listener.annotation(), Set.of("phase")).stream()
                .anyMatch(value -> value.toString().endsWith("BEFORE_COMMIT"));
        if (!ListenerTransactions.of(scan.context()).restricted(direct.isEmpty(), before)) {
            return;
        }
        boolean allowed = TransactionalAnnotations.findOwnBehaviorPropagation(transaction.get())
                .filter(Set.of("REQUIRES_NEW", "NOT_SUPPORTED")::contains).isPresent();
        if (!allowed) {
            scan.report(method, "При включённом управлении транзакциями эта версия Spring не зарегистрирует метод. "
                    + "Проверьте необходимость отдельной транзакции REQUIRES_NEW или режима NOT_SUPPORTED.");
        }
    }

    private static void condition(Review scan, Listener listener) {
        for (Expression expression : AnnotationValues.expressions(listener.annotation(), Set.of("condition"))) {
            Optional<String> value = AnnotationValues.text(expression, scan.classes());
            if (value.isEmpty()) {
                continue;
            }
            Matcher index = ROOT_ARGUMENT.matcher(value.get());
            if (index.find()) {
                int position = Integer.parseInt(index.group(1));
                int count = listener.method().getParameters().size();
                if (position < 0 || position >= count) {
                    scan.report(expression, "Позиция " + position + " недоступна в #root.args. "
                            + "Аргументов у метода " + count + ", индексация начинается с нуля.");
                }
            }
        }
    }

    private static void republished(Review scan, Listener listener) {
        MethodDeclaration method = listener.method();
        if (listener.transactional() || method.getType().isVoidType() || method.getBody().isEmpty()
                || Annotations.has(method, "Async") || disabled(listener.annotation())
                || !AnnotationValues.expressions(listener.annotation(), Set.of("condition")).isEmpty()) {
            return;
        }
        List<Statement> statements = method.getBody().get().getStatements();
        if (statements.isEmpty() || !(statements.getLast() instanceof ReturnStmt result)
                || result.getExpression().isEmpty() || method.getBody().get().findAll(ReturnStmt.class).size() != 1) {
            return;
        }
        Expression value = Nodes.unwrap(result.getExpression().get());
        boolean same = value instanceof NameExpr name && method.getParameters().size() == 1
                && method.getParameter(0).getNameAsString().equals(name.getNameAsString())
                && !ConstantValues.isReassigned(method.getParameter(0));
        if (same || value.isObjectCreationExpr()
                && listensTo(listener, value.asObjectCreationExpr().getType().getNameAsString())) {
            scan.report(result, "Spring опубликует результат, и слушатель снова получит это событие. "
                    + "Возвращайте void или событие другого типа.");
        }
    }

    private static boolean listensTo(Listener listener, String type) {
        if (!listener.types().isEmpty()) {
            return listener.types().stream().flatMap(value -> value.toClassExpr().stream())
                    .anyMatch(token -> LocalTypes.typeName(token.getType()).equals(type));
        }
        return listener.method().getParameters().size() == 1
                && LocalTypes.typeName(listener.method().getParameter(0).getType()).equals(type);
    }
}
