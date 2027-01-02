package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.Range;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class DuplicateStringLiteralRule extends AbstractRule {
    private static final String EXCEPTION_SUFFIX = "Exception";
    // Проверки аргументов, где строка - текст ошибки: Assert.notNull(x, "..."), Objects.requireNonNull(x, "...")
    private static final Set<String> MESSAGE_HOLDERS = Set.of("Assert", "Preconditions", "Validate", "Objects");
    private static final Set<String> MESSAGE_METHODS = Set.of("requireNonNull", "checkArgument", "checkState", "checkNotNull");

    private static final RuleParameter MIN_OCCURRENCES =
            new RuleParameter("min-occurrences", 3, "Со скольких повторений литерал считается дублем");

    // Короткие строки вроде "", ", " и "id" повторяются естественно
    private static final RuleParameter MIN_LENGTH =
            new RuleParameter("min-length", 5, "Литералы короче этой длины не учитываются");

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MIN_OCCURRENCES, MIN_LENGTH);
    }

    @Override
    public String code() {
        return RuleCodes.DUPLICATE_STRING_LITERAL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет строковые литералы, повторенные в файле " + value(MIN_OCCURRENCES)
                + " раза и больше";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        Map<String, List<StringLiteralExpr>> occurrences = new LinkedHashMap<>();
        for (StringLiteralExpr literal : sourceFile.nodesOf(StringLiteralExpr.class)) {
            String text = literal.asString();
            if (text.length() >= value(MIN_LENGTH) && !isExcluded(literal)) {
                occurrences.computeIfAbsent(text, key -> new ArrayList<>()).add(literal);
            }
        }

        List<Violation> findings = new ArrayList<>();
        int threshold = value(MIN_OCCURRENCES);
        Set<List<Range>> repetitions = new HashSet<>();
        for (Map.Entry<String, List<StringLiteralExpr>> entry : occurrences.entrySet()) {
            List<StringLiteralExpr> uses = entry.getValue();
            if (uses.size() < threshold) {
                continue;
            }
            uses.removeIf(literal -> isMessage(literal, true));
            if (!uses.isEmpty() && uses.size() >= threshold) {
                // Пара фрагментов в тех же конкатенациях образует один повторяющийся шаблон.
                List<Range> spans = uses.stream().map(DuplicateStringLiteralRule::template)
                        .flatMap(node -> node.getRange().stream()).toList();
                if (spans.size() == uses.size() && !repetitions.add(spans)) {
                    continue;
                }
                String lines = uses.stream().flatMap(literal -> literal.getBegin().stream())
                        .map(position -> position.line).distinct().limit(5)
                        .map(String::valueOf).collect(Collectors.joining(", "));
                findings.add(violation(sourceFile, uses.getFirst(), "Строковый литерал повторяется "
                        + uses.size() + " раз(а). Строки первых вхождений — " + lines
                        + ". Если все вхождения имеют общий смысл, дайте значению имя."));
            }
        }
        return findings;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    public static Node template(StringLiteralExpr literal) {
        Node part = literal;
        while (part.getParentNode().orElse(null) instanceof BinaryExpr sum
                && sum.getOperator() == BinaryExpr.Operator.PLUS) {
            part = sum;
        }
        return part;
    }

    // Аннотации и сами объявления констант не считаем; в тестах повторы строк - обычное дело
    private boolean isExcluded(StringLiteralExpr literal) {
        Node current = literal.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof AnnotationExpr
                    || (current instanceof FieldDeclaration field && field.isStatic() && field.isFinal())) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return TestClasses.isInside(literal);
    }

    // Текст сообщения для человека: в лог, в исключение, в проверку аргумента. Одинаковые сообщения в соседних
    // методах естественны, а вынос их в константы код не улучшает
    private boolean isMessage(Node value, boolean allowLocal) {
        Node part = value;
        Node parent = part.getParentNode().orElse(null);
        while (parent instanceof BinaryExpr || parent instanceof EnclosedExpr
                || parent instanceof ConditionalExpr branch && branch.getCondition() != part
                || parent instanceof MethodCallExpr call && isFormatTemplate(call, part)) {
            part = parent;
            parent = part.getParentNode().orElse(null);
        }
        if (parent instanceof ObjectCreationExpr creation) {
            return creation.getType().getNameAsString().endsWith(EXCEPTION_SUFFIX);
        }
        if (parent instanceof VariableDeclarator local && allowLocal
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                && !ConstantValues.isReassigned(local)) {
            return usedOnlyForMessages(local);
        }
        if (!(parent instanceof MethodCallExpr call)) {
            return false;
        }
        return Loggers.isLogCall(call) || MESSAGE_METHODS.contains(call.getNameAsString())
                || call.getScope().map(MethodCalls::receiverName).filter(MESSAGE_HOLDERS::contains).isPresent();
    }

    private boolean isFormatTemplate(MethodCallExpr call, Node part) {
        if (call.getNameAsString().equals("formatted")) {
            return call.getScope().orElse(null) == part;
        }
        if (!call.getNameAsString().equals("format") || !MethodCalls.isStaticCallOn(call, "java.lang.String")
                || call.getArguments().isEmpty()) {
            return false;
        }
        return call.getArgument(0) == part || call.getArguments().size() > 1 && call.getArgument(1) == part
                && LocalTypes.typeOf(call.getArgument(0)).filter("Locale"::equals).isPresent();
    }

    private boolean usedOnlyForMessages(VariableDeclarator local) {
        Node method = Nodes.enclosingCallable(local).orElse(null);
        if (method == null) {
            return false;
        }
        boolean found = false;
        for (NameExpr use : method.findAll(NameExpr.class)) {
            if (!use.getNameAsString().equals(local.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != local) {
                continue;
            }
            if (!isMessage(use, false)) {
                return false;
            }
            found = true;
        }
        return found;
    }
}
