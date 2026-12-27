package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Событие для @TransactionalEventListener опубликовано там, где транзакции нет. Такой слушатель ждет
 * коммита, а без транзакции ждать нечего - Spring молча отбрасывает событие, и слушатель не вызывается.
 */
@Component
public class TransactionalEventOutsideTransactionRule extends AbstractRule implements ProjectRule {
    private static final RuleParameter MAX_CALL_DEPTH = new RuleParameter(
            RuleSettings.MAX_CALL_DEPTH, 3,
            "На сколько вызовов вверх от места публикации искать транзакционный метод; 0 - только в самом методе");
    private static final String LISTENER = "TransactionalEventListener";
    private static final String FALLBACK = "fallbackExecution";
    private static final String PUBLISH = "publishEvent";
    // Слушатель любых событий: какое именно ему предназначено, по типу не узнать
    private static final Set<String> ANY_EVENT = Set.of("Object", "ApplicationEvent", "PayloadApplicationEvent");
    private static final Set<String> SPRING_PUBLISHERS = Set.of("ApplicationEventPublisher", "ApplicationContext",
            "ConfigurableApplicationContext", "GenericApplicationContext", "WebApplicationContext");

    public record Listener(String event, MethodDeclaration method, Optional<TypeDeclaration<?>> type) {
    }

    @Override
    public String code() {
        return RuleCodes.TRANSACTIONAL_EVENT_OUTSIDE_TRANSACTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет события для @TransactionalEventListener, которые публикуются вне транзакции";
    }

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_CALL_DEPTH);
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Listener> listeners = listenersOf(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        if (listeners.isEmpty()) {
            return violations;
        }
        CallGraph graph = CallGraph.of(sourceFiles);
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        for (SourceFile sourceFile : sourceFiles) {
            for (MethodCallExpr publish : sourceFile.nodesOf(MethodCallExpr.class)) {
                if (!PUBLISH.equals(publish.getNameAsString()) || publish.getArguments().size() != 1) {
                    continue;
                }
                if (!springPublisher(publish, graph) || Nodes.enclosingCallable(publish).isEmpty()) {
                    continue;
                }
                Optional<Listener> listener = listener(publish.getArgument(0), listeners, classes);
                if (listener.isPresent() && !TransactionScopes.isInTransaction(publish, graph, value(MAX_CALL_DEPTH))) {
                    violations.add(violation(sourceFile, publish.getName(), message(publish, listener.get())));
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private String message(MethodCallExpr publish, Listener listener) {
        String owner = listener.method().findAncestor(ClassOrInterfaceDeclaration.class)
                .map(type -> type.getNameAsString() + ".")
                .orElse("");
        return "Событие " + listener.event() + " может публиковаться вне транзакции ('" + publish + "'), а слушатель '"
                + owner + listener.method().getNameAsString() + "' помечен @TransactionalEventListener: без активной"
                + " транзакции такой слушатель не вызывается вовсе, и ошибки при этом нет; публикуйте событие"
                + " внутри @Transactional-метода либо задайте слушателю fallbackExecution = true";
    }

    // Список классов из аннотации ограничивает широкие параметры наподобие Object.
    private List<Listener> listenersOf(List<SourceFile> sourceFiles) {
        List<Listener> listeners = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                Optional<AnnotationExpr> annotation = Annotations.findEffective(method, Set.of(LISTENER))
                        .filter(found -> AnnotationOrigin.matches(found, "org.springframework.transaction.event"));
                if (annotation.isEmpty() || method.getParameters().size() > 1 || fallback(annotation.get())) {
                    continue;
                }
                List<Expression> types = AnnotationValues.expressions(annotation.get(), Set.of("value", "classes"));
                if (types.isEmpty() && method.getParameters().size() == 1) {
                    addType(listeners, method, method.getParameter(0).getType());
                } else {
                    types.forEach(type -> type.toClassExpr().ifPresent(token -> addType(listeners, method, token.getType())));
                }
            }
        }
        return listeners;
    }

    private boolean fallback(AnnotationExpr listener) {
        return AnnotationValues.expressions(listener, Set.of(FALLBACK)).stream()
                .anyMatch(value -> ConstantValues.condition(value).orElse(true));
    }

    private void addType(List<Listener> listeners, MethodDeclaration method, Type type) {
        String name = LocalTypes.typeName(type);
        if (!ANY_EVENT.contains(name)) {
            String qualified = type.toClassOrInterfaceType().map(ClassOrInterfaceType::getNameWithScope).orElse(name);
            listeners.add(new Listener(name, method, ProjectDeclarations.of(type).find(qualified, type)));
        }
    }

    private boolean springPublisher(MethodCallExpr publish, CallGraph graph) {
        if (publish.getScope().isPresent() && LocalTypes.typeOf(publish.getScope().get())
                .filter(SPRING_PUBLISHERS::contains).isPresent()) {
            return true;
        }
        // Одноимённый метод собственной шины событий не задействует слушателей Spring.
        return graph.targetsOf(publish).isEmpty();
    }

    private Optional<Listener> listener(Expression argument, List<Listener> listeners, ProjectClasses classes) {
        Expression value = Nodes.unwrap(argument);
        Optional<String> type = value.isObjectCreationExpr()
                ? Optional.of(value.asObjectCreationExpr().getType().getNameWithScope())
                : LocalTypes.typeOf(value);
        if (type.isEmpty()) {
            return Optional.empty();
        }
        String name = type.get().substring(type.get().lastIndexOf('.') + 1);
        ProjectDeclarations declarations = ProjectDeclarations.of(value);
        Optional<TypeDeclaration<?>> event = declarations.find(type.get(), value)
                .or(() -> classes.find(name).map(found -> found));
        Optional<Listener> direct = match(listeners, name, event);
        if (direct.isPresent() || event.isEmpty()) {
            return direct;
        }
        List<TypeDeclaration<?>> hierarchy = new ArrayList<>();
        hierarchy.add(event.get());
        hierarchy.addAll(declarations.ancestors(event.get()));
        for (TypeDeclaration<?> child : hierarchy) {
            for (ClassOrInterfaceType parent : ProjectDeclarations.declaredParents(child)) {
                Optional<Listener> inherited = match(listeners, parent.getNameAsString(),
                        declarations.find(parent.getNameWithScope(), parent));
                if (inherited.isPresent()) {
                    return inherited;
                }
            }
        }
        return Optional.empty();
    }

    private Optional<Listener> match(List<Listener> listeners, String event, Optional<TypeDeclaration<?>> type) {
        return listeners.stream().filter(listener -> listener.event().equals(event))
                .filter(listener -> type.isEmpty() || listener.type().isEmpty() || listener.type().get() == type.get())
                .findFirst();
    }
}
