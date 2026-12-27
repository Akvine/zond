package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractNullInputRule;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NullInputs;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * null и коллекции из List.of(), Set.of(), Map.of(). Они не допускают null ни внутри, ни в запросе:
 * {@code List.of(a, null)} бросает NullPointerException при создании, а {@code List.of(a).contains(null)} -
 * при поиске, хотя у ArrayList тот же вызов просто вернул бы false.
 */
@Component
public class NullInImmutableCollectionRule extends AbstractNullInputRule {
    private static final Set<String> NULLABLE_ANNOTATIONS = Set.of("Nullable", "CheckForNull");
    // @RequestParam(required = false) String type: параметра в запросе может не быть
    private static final String OPTIONAL_PARAMETER = "required = false";
    private static final String OR_ELSE = "orElse";

    @Override
    protected Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.NULL_IMMUTABLE_INPUT);
    }

    @Override
    public String code() {
        return RuleCodes.NULL_IN_IMMUTABLE_COLLECTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет null в List.of(), Set.of(), Map.of() и поиск null в таких коллекциях:"
                + " contains(null) бросает NullPointerException";
    }

    @Override
    protected List<Violation> inspectCalls(List<SourceFile> files) {
        return files.stream().flatMap(file -> inspect(file).stream()).toList();
    }

    private List<Violation> inspect(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            boolean factory = NullInputs.immutableFactory(call);
            if ((!factory && !NullInputs.lookup(call)) || handled(call)) {
                continue;
            }
            if (factory && call.getArguments().stream()
                    .map(Nodes::unwrap).anyMatch(Expression::isNullLiteralExpr)) {
                violations.add(violation(sourceFile, call,
                        "null в '" + describe(call) + "': такие коллекции null не допускают, вызов закончится"
                                + " NullPointerException; уберите null либо создайте обычную коллекцию -"
                                + " new ArrayList<>(...), Arrays.asList(...), new HashMap<>()"));
                continue;
            }
            if (!NullInputs.lookup(call)) {
                continue;
            }
            Expression argument = Nodes.unwrap(call.getArgument(0));
            Optional.ofNullable(NullInputs.immutableSource(call.getScope().orElseThrow())).map(this::describe)
                    .flatMap(source -> nullReason(argument).map(reason -> violation(sourceFile, call,
                            "'" + call + "' на коллекции из " + source + ": она не допускает null даже в запросе -"
                                    + " " + call.getNameAsString() + "(null) бросает NullPointerException, а не"
                                    + " возвращает false, - а " + reason + "; проверьте значение на null заранее"
                                    + " либо храните данные в обычной коллекции: new ArrayList<>(...),"
                                    + " new HashSet<>(...)")))
                    // Значение только может оказаться null - такая находка мягче
                    .map(violation -> argument.isNullLiteralExpr() ? violation : violation.withLevel(ErrorLevel.MAJOR))
                    .ifPresent(violations::add);
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private String describe(MethodCallExpr factory) {
        return factory.getScope().map(scope -> scope + ".").orElse("") + factory.getNameAsString() + "(...)";
    }

    /**
     * @return почему аргумент может оказаться null; пусто, если по коду этого не видно либо значение уже проверено
     */
    private Optional<String> nullReason(Expression argument) {
        if (argument.isNullLiteralExpr()) {
            return Optional.of("здесь ищут именно null");
        }
        // ALLOWED.contains(found.orElse(null))
        if (endsWithOrElseNull(argument)) {
            return Optional.of("'" + argument + "' дает null для пустого Optional");
        }
        if (!argument.isNameExpr()) {
            return Optional.empty();
        }
        String name = argument.asNameExpr().getNameAsString();
        if (Guards.isGuarded(argument, check -> Guards.isNullCheck(check, name))) {
            return Optional.empty();
        }
        Optional<Node> declaration = LocalTypes.findDeclaration(argument);
        if (declaration.isPresent() && declaration.get() instanceof Parameter parameter) {
            boolean nullable = Annotations.hasAny(parameter, NULLABLE_ANNOTATIONS)
                    || parameter.getAnnotations().stream().anyMatch(annotation -> annotation.toString().contains(OPTIONAL_PARAMETER));
            return nullable ? Optional.of("параметр '" + name + "' объявлен необязательным") : Optional.empty();
        }
        return declaration
                .filter(found -> found instanceof VariableDeclarator && !ConstantValues.isReassigned(found))
                .flatMap(found -> ((VariableDeclarator) found).getInitializer())
                .map(Nodes::unwrap)
                .filter(initializer -> initializer.isNullLiteralExpr() || endsWithOrElseNull(initializer))
                .map(initializer -> "в '" + name + "' может лежать null (" + initializer + ")");
    }

    private boolean endsWithOrElseNull(Expression expression) {
        return expression.isMethodCallExpr()
                && OR_ELSE.equals(expression.asMethodCallExpr().getNameAsString())
                && expression.asMethodCallExpr().getArguments().size() == 1
                && Nodes.unwrap(expression.asMethodCallExpr().getArgument(0)).isNullLiteralExpr()
                && expression.asMethodCallExpr().getScope().filter(new OptionalPresence()::alwaysPresent).isEmpty();
    }
}
