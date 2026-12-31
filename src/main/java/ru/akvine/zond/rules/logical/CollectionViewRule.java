package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.performance.DataSteps;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.iteration.ListEffects;
import ru.akvine.zond.rules.support.iteration.ListMutation;
import ru.akvine.zond.rules.support.iteration.ListStorage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Представление коллекции, принятое за копию. Collections.unmodifiableList(list) и list.subList(a, b) данных
 * не копируют: это окна в исходную коллекцию. Изменения исходной коллекции видны сквозь unmodifiable-обертку,
 * а после изменения размера исходного списка любое обращение к его subList бросает
 * ConcurrentModificationException.
 */
@Component
public class CollectionViewRule extends AbstractRule implements ProjectRule {
    private static final Set<String> UNMODIFIABLE_VIEWS = Set.of(
            "unmodifiableList", "unmodifiableSet", "unmodifiableMap", "unmodifiableCollection", "unmodifiableSortedSet",
            "unmodifiableSortedMap");


    @Override
    public String code() {
        return RuleCodes.COLLECTION_VIEW_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет представления коллекций, принятые за копии: Collections.unmodifiableList от"
                + " чужой коллекции в поле и subList, который переживает изменение исходного списка";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> violations = new ArrayList<>();
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        for (SourceFile source : sources) {
            List<Violation> file = new ArrayList<>();
            checkStoredViews(source, file);
            checkReturnedViews(source, file);
            checkChangesUnderView(source, file, new ListEffects(sources), steps);
            file.sort(Comparator.comparingInt(Violation::line));
            violations.addAll(file);
        }
        return violations;
    }

    // Представление сохраняют в поле, как будто это копия
    public void checkStoredViews(SourceFile sourceFile, List<Violation> violations) {
        for (AssignExpr assignment : sourceFile.nodesOf(AssignExpr.class)) {
            Expression value = Nodes.unwrap(assignment.getValue());
            if (!value.isMethodCallExpr() || !isField(assignment.getTarget())) {
                continue;
            }
            MethodCallExpr call = value.asMethodCallExpr();
            // this.items = Collections.unmodifiableList(items): вызывающий код держит ссылку на исходный список
            if (isUnmodifiableView(call) && isParameter(call.getArgument(0))) {
                violations.add(violation(sourceFile, call,
                        "'" + label(call) + "' сохраняется в поле: это представление, а не копия. Вызывающий код"
                                + " по-прежнему держит исходную коллекцию и может ее менять - изменения будут видны"
                                + " и здесь, так что неизменяемым объект не стал; сохраняйте копию: List.copyOf(...),"
                                + " Set.copyOf(...), Map.copyOf(...)").withLevel(ErrorLevel.MINOR));
            }
            if (isSubList(call)) {
                violations.add(violation(sourceFile, call,
                        "'" + label(call) + "' сохраняется в поле: subList - окно в исходный список, а не копия."
                                + " Оно держит в памяти весь исходный список, а после изменения его размера любое"
                                + " обращение к окну бросает ConcurrentModificationException; сохраняйте копию:"
                                + " List.copyOf(list.subList(...)) либо new ArrayList<>(list.subList(...))")
                        .withLevel(ErrorLevel.MINOR));
            }
        }
    }

    // return items.subList(0, 10), где items - поле: наружу уходит окно во внутренний список
    public void checkReturnedViews(SourceFile sourceFile, List<Violation> violations) {
        for (ReturnStmt statement : sourceFile.nodesOf(ReturnStmt.class)) {
            Optional<MethodCallExpr> view = statement.getExpression().map(Nodes::unwrap)
                    .filter(Expression::isMethodCallExpr)
                    .map(Expression::asMethodCallExpr)
                    .filter(this::isSubList)
                    .filter(call -> call.getScope().filter(this::isField).isPresent());
            view.ifPresent(call -> violations.add(violation(sourceFile, call,
                    "Метод возвращает '" + label(call) + "' - окно во внутренний список, а не копию: когда"
                            + " размер списка изменится, вызывающий код получит ConcurrentModificationException на"
                            + " первом же обращении к результату, а через само окно сможет менять внутренний список;"
                            + " возвращайте копию: List.copyOf(...)").withLevel(ErrorLevel.MINOR)));
        }
    }

    public void checkChangesUnderView(SourceFile sourceFile, List<Violation> violations,
                                      ListEffects effects, DataSteps steps) {
        Map<Node, SliceUses> indexes = new IdentityHashMap<>();
        for (VariableDeclarator variable : sourceFile.nodesOf(VariableDeclarator.class)) {
            MethodCallExpr view = variable.getInitializer().map(Nodes::unwrap)
                    .filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr).orElse(null);
            if (view == null || variable.getParentNode().filter(FieldDeclaration.class::isInstance).isPresent()) {
                continue;
            }
            if (isSubList(view)) {
                Node owner = Nodes.invocationOwner(view).orElse(null);
                if (owner != null) {
                    SliceUses.Fault fault = indexes.computeIfAbsent(owner, entry -> new SliceUses(entry, effects)).check(view);
                    if (fault != null) {
                        violations.add(reportSlice(sourceFile, variable, fault, steps));
                    }
                }
            } else if (isUnmodifiableView(view) && !ConstantValues.isReassigned(variable)) {
                Expression source = view.getArgument(0);
                clearBeforeUse(variable, source).ifPresent(change -> violations.add(
                        violation(sourceFile, change, "Очистка '" + Nodes.receiverLabel(source)
                                + "' очищает и представление '" + variable.getNameAsString()
                                + "'. Если нужна копия до очистки, используйте List.copyOf, Set.copyOf или Map.copyOf.")
                                .withConfidence(Confidence.PROBABLE)));
            }
        }
    }

    public Violation reportSlice(SourceFile file, VariableDeclarator variable, SliceUses.Fault fault, DataSteps steps) {
        ListMutation change = fault.write().mutation();
        String operation = change.changesSize() ? "может изменить структуру списка" : "может сменить версию списка"
                + " даже без изменения размера";
        String message = "'" + label(change.site()) + "' " + operation + ", пока жив его subList '"
                + variable.getNameAsString() + "' (строка " + variable.getBegin().map(position -> position.line).orElse(0)
                + "). При обращении к срезу возможен ConcurrentModificationException."
                + " Создайте срез после записи или сохраните независимую копию до неё.";
        Node anchor = change.site() == change.operation() ? change.site() : fault.write().execution();
        Violation issue = violation(file, anchor, message);
        if (steps == null) {
            return issue;
        }
        steps.add(variable, "Создание среза");
        if (fault.write().execution() != change.site()) {
            steps.add(fault.write().execution(), "Вызов обработчика");
        }
        if (change.operation() != change.site()) {
            steps.add(change.site(), "Передача коллекции в обработчик");
        }
        steps.add(change.operation(), "Изменение общей коллекции");
        steps.add(fault.read().name(), "Обращение к прежнему срезу");
        return steps.finish(issue);
    }

    /** В отчёт допустимы имена, границы среза и пустые конструкторы, но не значения данных. */
    public static String label(MethodCallExpr call) {
        if (call.getScope().filter(scope -> !scope.isNameExpr() && !scope.isThisExpr()).isPresent()) {
            return Nodes.receiverLabel(call);
        }
        for (Expression argument : call.getArguments()) {
            if (argument.isNameExpr() || ListStorage.slice(call) && argument.isIntegerLiteralExpr()) {
                continue;
            }
            if (!argument.isObjectCreationExpr() || !argument.asObjectCreationExpr().getArguments().isEmpty()
                    || argument.asObjectCreationExpr().getAnonymousClassBody().isPresent()
                    || argument.asObjectCreationExpr().getScope().isPresent()) {
                return Nodes.receiverLabel(call);
            }
        }
        return Nodes.text(call);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public Optional<MethodCallExpr> clearBeforeUse(VariableDeclarator view, Expression collection) {
        Node callable = Nodes.enclosingCallable(view).orElse(null);
        Node original = LocalTypes.aliasRoot(collection).orElse(null);
        if (callable == null || original == null || ConstantValues.isReassigned(original)) {
            return Optional.empty();
        }
        List<NameExpr> uses = callable.findAll(NameExpr.class, use ->
                use.getNameAsString().equals(view.getNameAsString())
                        && LocalTypes.findDeclaration(use).orElse(null) == view
                        && !Nodes.isInNestedScope(use, callable) && SliceUses.observes(use)
                        && !(use.getParentNode().orElse(null) instanceof MethodCallExpr call
                        && Evidence.named(call, "size", "isEmpty")));
        return callable.findFirst(MethodCallExpr.class, change ->
                change.getNameAsString().equals("clear") && change.getArguments().isEmpty()
                        && !Nodes.isInNestedScope(change, callable) && !ConstantValues.isUnreachable(change, null)
                        && Evidence.before(view, change)
                        && change.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == original
                        && uses.stream().anyMatch(use -> Evidence.before(change, use) && Evidence.before(view, use)));
    }

    public boolean isUnmodifiableView(MethodCallExpr call) {
        return UNMODIFIABLE_VIEWS.contains(call.getNameAsString()) && call.getArguments().size() == 1
                && LibrarySymbols.on(call, "java.util.Collections");
    }

    public boolean isSubList(MethodCallExpr call) {
        if (!ListStorage.slice(call)) {
            return false;
        }
        Expression source = call.getScope().orElseThrow();
        return LinearSources.isList(source) || source instanceof MethodCallExpr nested && ListStorage.slice(nested)
                || LocalTypes.typeOf(source).isEmpty();
    }

    public boolean isParameter(Expression expression) {
        return LocalTypes.findDeclaration(Nodes.unwrap(expression)).filter(found -> found instanceof Parameter).isPresent();
    }

    // this.items либо items, объявленное полем
    public boolean isField(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isFieldAccessExpr()) {
            return value.asFieldAccessExpr().getScope().isThisExpr();
        }
        return value.isNameExpr() && LocalTypes.findDeclaration(value)
                .flatMap(Node::getParentNode)
                .filter(parent -> parent instanceof FieldDeclaration)
                .isPresent();
    }
}
