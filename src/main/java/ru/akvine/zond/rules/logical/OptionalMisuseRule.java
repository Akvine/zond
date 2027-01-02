package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AssertedValues;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalFailures;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.OptionalSelection;
import ru.akvine.zond.rules.support.StreamCardinality;
import ru.akvine.zond.rules.support.StreamPresence;
import ru.akvine.zond.rules.support.optional.JupiterInvocations;
import ru.akvine.zond.rules.support.optional.OptionalReadProof;
import ru.akvine.zond.rules.support.optional.OptionalTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class OptionalMisuseRule extends AbstractRule implements ProjectRule {
    private static final String OPTIONAL = "Optional";
    private static final String GET = "get";
    private static final String IS_PRESENT = "isPresent";
    private static final String IS_EMPTY = "isEmpty";
    private static final String ANY_MATCH = "anyMatch";
    private static final Set<String> IF_PRESENT = Set.of("ifPresent", "ifPresentOrElse");

    // Методы, которые возвращают Optional: вызов get() сразу после них ничем не защищен
    private static final Set<String> OPTIONAL_SOURCES = Set.of("findFirst", "findAny", "findById", "ofNullable");
    // Операции Optional, после которых значение есть, только если оно было и до них
    private static final Set<String> PRESERVING = Set.of("map", "flatMap", "filter");
    // OptionalInt, OptionalLong, OptionalDouble: итоги числовых стримов
    private static final Set<String> PRIMITIVE_GETS = Set.of("getAsInt", "getAsLong", "getAsDouble");
    private static final Set<String> PRIMITIVE_SOURCES = Set.of("max", "min", "average", "findFirst", "findAny", "reduce");
    private static final String STREAM = "stream";
    private static final Set<String> OPTIONAL_TYPES = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");

    @Override
    public String code() {
        return RuleCodes.OPTIONAL_MISUSE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет Optional.get() без проверки и return null из методов, возвращающих Optional";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        JupiterInvocations callbacks = new JupiterInvocations(sources);
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sources) {
            findings.addAll(check(source, callbacks));
        }
        return findings;
    }

    private List<Violation> check(SourceFile sourceFile, JupiterInvocations callbacks) {
        List<Violation> violations = new ArrayList<>();
        OptionalPresence presence = new OptionalPresence(sourceFile, callbacks);
        OptionalReadProof proof = new OptionalReadProof(sourceFile, presence);

        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (!OPTIONAL_TYPES.contains(LocalTypes.typeName(method.getType()))) {
                continue;
            }
            for (ReturnStmt returnStmt : method.findAll(ReturnStmt.class)) {
                boolean returnsNull = returnStmt.getExpression().filter(Expression::isNullLiteralExpr).isPresent();
                if (returnsNull && !Nodes.isInNestedScope(returnStmt, method)) {
                    violations.add(violation(sourceFile, returnStmt,
                            "Метод '" + method.getNameAsString() + "' возвращает Optional, но отдает null:"
                                    + " вызывающий код получит NullPointerException; верните Optional.empty()"));
                }
            }
        }

        for (MethodReferenceExpr reference : sourceFile.nodesOf(MethodReferenceExpr.class)) {
            if (OptionalSelection.unchecked(reference, presence)) {
                Violation finding = access(sourceFile, reference, "Ссылка '" + Nodes.text(reference)
                        + "' читает значение при обработке потока. Пустой Optional приведёт к NoSuchElementException."
                        + " Отберите заполненные элементы или используйте flatMap с Optional::stream.");
                violations.add(ExecutionSources.test(sourceFile) ? finding.withConfidence(Confidence.SUSPICION) : finding);
            }
        }
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!call.getArguments().isEmpty() || call.getScope().isEmpty()) {
                continue;
            }
            Expression scope = Nodes.unwrap(call.getScope().get());
            boolean primitive = PRIMITIVE_GETS.contains(call.getNameAsString());
            if (primitive ? !isUncheckedPrimitiveGet(call, presence)
                    : !GET.equals(call.getNameAsString()) || !unchecked(scope, call, presence)) {
                continue;
            }
            OptionalReadProof.Proof result = proof.assess(call, scope);
            if (!result.safe()) {
                boolean test = ExecutionSources.test(sourceFile);
                String message = primitive ? primitiveAdvice(call) : advice(call, test);
                Violation finding = violation(sourceFile, call, message)
                        .withEvidence(FindingEvidence.at(call, FindingEvidence.Kind.RULE, result.failures()));
                violations.add(test ? finding.withConfidence(Confidence.SUSPICION) : finding);
            }
        }
        return violations;
    }

    public boolean unchecked(Expression scope, MethodCallExpr call, OptionalPresence presence) {
        return (isUncheckedSource(scope) && !presence.alwaysPresent(scope) || isUncheckedVariable(scope, call, presence))
                && !OptionalFailures.handled(call);
    }

    public String advice(MethodCallExpr call, boolean test) {
        if (test) {
            return "Optional.get() в тесте без проверки наличия значения."
                    + " При пустом результате NoSuchElementException затруднит диагностику."
                    + " Проверьте содержимое Optional или добавьте пояснение через orElseThrow(...)";
        }
        return "Optional.get() без проверки в '" + call + "'. Для пустого Optional возникнет"
                + " NoSuchElementException. Используйте orElseThrow(), orElse() или ifPresent().";
    }

    public Violation access(SourceFile file, Node call, String message) {
        return violation(file, call, message)
                .withEvidence(FindingEvidence.at(call, FindingEvidence.Kind.RULE, List.of()));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public String primitiveAdvice(MethodCallExpr call) {
        String type = primitiveType(call.getNameAsString());
        String operation = call.getScope().map(Nodes::unwrap).flatMap(Expression::toMethodCallExpr)
                .map(source -> " сразу после '" + source.getNameAsString() + "()'").orElse("");
        return "'" + call.getNameAsString() + "()' без проверки" + operation + ". Если " + type
                + " пуст, возникнет NoSuchElementException. Проверьте isPresent() или используйте orElse(...).";
    }

    public String primitiveType(String method) {
        return switch (method) {
            case "getAsInt" -> "OptionalInt";
            case "getAsLong" -> "OptionalLong";
            case "getAsDouble" -> "OptionalDouble";
            default -> "";
        };
    }

    public boolean isUncheckedPrimitiveGet(MethodCallExpr call, OptionalPresence presence) {
        if (!call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        String type = primitiveType(call.getNameAsString());
        String declared = OptionalTypes.typeOf(scope).orElse("");
        boolean terminal = scope instanceof MethodCallExpr source
                && (PRIMITIVE_SOURCES.contains(source.getNameAsString())
                && source.getArguments().size() <= 1 && StreamCardinality.streamReceiver(source)
                || source.getNameAsString().equals("empty") && LibrarySymbols.on(source, "java.util." + type));
        if ((!type.equals(declared) && !(terminal && declared.isEmpty()))
                || !LibraryTypes.compatible(scope, type, "java.util." + type)
                || presence.alwaysPresent(scope) || OptionalFailures.handled(call)
                || isInsideOwnChain(call, scope, presence) || OptionalSelection.selected(scope, presence)) {
            return false;
        }
        return !Guards.isProven(call, (check, truth) -> presence.proves(check, truth, scope),
                assertion -> AssertedValues.provesPresent(assertion, scope));
    }

    // stream.findFirst().get(), repository.findById(id).get()
    private boolean isUncheckedSource(Expression scope) {
        if (!(scope instanceof MethodCallExpr source)) {
            return false;
        }
        String method = source.getNameAsString();
        if (OPTIONAL_SOURCES.contains(method)) {
            return OptionalTypes.typeOf(source).filter(type -> !type.equals(OPTIONAL)).isEmpty()
                    && LibraryTypes.compatible(source, OPTIONAL, "java.util.Optional");
        }
        return (method.equals("reduce") || method.equals("min") || method.equals("max"))
                && source.getArguments().size() == 1 && StreamCardinality.streamReceiver(source);
    }

    // Переменная типа Optional, до get() которой выполнение доходит без isPresent() / isEmpty(),
    // в том числе через цепочку: value.filter(...).isPresent()
    private boolean isUncheckedVariable(Expression scope, MethodCallExpr call, OptionalPresence presence) {
        Optional<Expression> list = scope.toMethodCallExpr()
                .filter(read -> GET.equals(read.getNameAsString()) && read.getArguments().size() == 1)
                .flatMap(MethodCallExpr::getScope);
        if (OptionalTypes.typeOf(scope).or(() -> list.flatMap(ElementTypes::listElement).map(LocalTypes::typeName))
                .filter(OPTIONAL::equals).isEmpty() || !LibraryTypes.compatible(scope, OPTIONAL, "java.util.Optional")) {
            return false;
        }
        if (presence.alwaysPresent(scope) || isInsideOwnChain(call, scope, presence) || OptionalSelection.selected(scope, presence)) {
            return false;
        }
        return !Guards.isProven(call, (check, truth) -> presence.proves(check, truth, scope)
                        || list.isPresent() && allPresent(check, truth, list.get(), call, presence),
                assertion -> AssertedValues.provesPresent(assertion, scope));
    }

    // if (items.stream().anyMatch(Optional::isEmpty)) return; ... items.get(i).get()
    public boolean allPresent(Expression check, boolean truth, Expression list, MethodCallExpr usage,
                              OptionalPresence presence) {
        if (!(check instanceof MethodCallExpr match) || match.getArguments().size() != 1
                || !match.getArgument(0).isMethodReferenceExpr()
                || !(match.getScope().orElse(null) instanceof MethodCallExpr stream)
                || !STREAM.equals(stream.getNameAsString()) || stream.getScope().isEmpty()) {
            return false;
        }
        String predicate = match.getArgument(0).asMethodReferenceExpr().getIdentifier();
        boolean proves = truth && "allMatch".equals(match.getNameAsString()) && IS_PRESENT.equals(predicate)
                || !truth && ANY_MATCH.equals(match.getNameAsString()) && IS_EMPTY.equals(predicate);
        return proves && presence.elements().unchanged(stream.getScope().get(), list, null, check, usage);
    }

    // block.flatMap(...).filter(parent -> block.get()...): лямбда вызывается, только когда значение есть
    private boolean isInsideOwnChain(Node usage, Expression scope, OptionalPresence presence) {
        Optional<LambdaExpr> lambda = usage.findAncestor(LambdaExpr.class);
        while (lambda.isPresent()) {
            if (lambda.get().getParentNode().orElse(null) instanceof MethodCallExpr call
                    && (IF_PRESENT.contains(call.getNameAsString()) || PRESERVING.contains(call.getNameAsString()))
                    && !call.getArguments().isEmpty() && call.getArgument(0) == lambda.get()
                    && call.getScope().filter(receiver -> presence.requiredFor(receiver, scope)).isPresent()) {
                return true;
            }
            lambda = lambda.get().findAncestor(LambdaExpr.class);
        }
        return false;
    }
}
