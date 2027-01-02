package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class LostExceptionCauseRule extends AbstractRule {
    private static final Set<String> BAD_INPUT = Set.of(
            "NumberFormatException", "DateTimeParseException", "ParseException", "InputMismatchException",
            // Невозможная ситуация: класс клонируемый, кодировка UTF-8 есть всегда
            "CloneNotSupportedException", "UnsupportedEncodingException",
            // В стеке таймаута и прерывания только место ожидания - его видно и по стеку нового исключения
            "TimeoutException", "InterruptedException",
            // Неверная строка: адрес, шаблон. Причина - сама строка, ее называет новое исключение
            "MalformedURLException", "URISyntaxException", "PatternSyntaxException",
            // Поиск по имени ничего не нашел: в стеке одна строка самого поиска
            "NoSuchMethodException", "NoSuchFieldException", "NoSuchAlgorithmException",
            "NoSuchElementException");
    // У нового исключения нет конструктора с причиной: ParseException и NumberFormatException сообщают о неверном
    // вводе (throw new ParseException("A numeric value between 1 and 5 must follow the '#' option", i)),
    // InterruptedException передает прерывание дальше
    private static final Set<String> WITHOUT_CAUSE_CONSTRUCTOR = Set.of(
            "ParseException", "NumberFormatException", "InputMismatchException", "InterruptedException");
    // EntityType.valueOf(type), UUID.fromString(id), Integer.parseInt(page): в try только разбор строки
    private static final String ILLEGAL_ARGUMENT = "IllegalArgumentException";
    private static final Set<String> PARSE_METHODS = Set.of("valueOf", "fromString");
    private static final String PARSE_PREFIX = "parse";

    @Override
    public String code() {
        return RuleCodes.LOST_EXCEPTION_CAUSE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет в catch создание нового исключения без передачи исходного как причины";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (CatchClause clause : sourceFile.nodesOf(CatchClause.class)) {
            if (isBadInput(clause)) {
                continue;
            }
            List<ThrowStmt> exits = clause.getBody().findAll(ThrowStmt.class, statement ->
                    statement.findAncestor(CatchClause.class).orElse(null) == clause
                            && !Nodes.isInNestedScope(statement, clause));
            if (exits.isEmpty()) {
                continue;
            }
            String caught = clause.getParameter().getNameAsString();
            Map<ThrowStmt, String> lost = new ExceptionCauses(clause).analyze();
            Map<ThrowStmt, String> possible = lost.size() == exits.size() ? Map.of()
                    : new ExceptionCauses(clause).assumingEmptyCause();
            for (ThrowStmt throwStmt : exits) {
                String created = lost.getOrDefault(throwStmt, possible.get(throwStmt));
                if (created != null && !isClassified(throwStmt, clause, caught)
                        && !WITHOUT_CAUSE_CONSTRUCTOR.contains(created)
                        && !ValidationConversions.translatesEnum(clause, created)) {
                    String advice = created.equals("InterruptedIOException")
                            ? "Повторно выбросьте '" + caught + "' или сохраните причину через initCause()."
                            : "Проверьте, что конструктор передаёт '" + caught
                                    + "' как причину в конструктор суперкласса или в initCause().";
                    String title = "В цепочке причин " + created + " отсутствует исходное исключение '" + caught + "'. ";
                    if (!lost.containsKey(throwStmt)) {
                        violations.add(violation(sourceFile, throwStmt, "Если у '" + caught
                                + "' нет вложенной причины, " + created + " потеряет стек исходного исключения. "
                                + "Передайте само исключение или проверьте результат getCause().")
                                .withConfidence(Confidence.SUSPICION));
                    } else if (numericInput(clause)) {
                        violations.add(violation(sourceFile, throwStmt, title
                                + "Для проверки числового ввода достаточно обработать NumberFormatException."
                                + " Если возможны другие сбои, сохраните их причины.")
                                .withConfidence(Confidence.SUSPICION));
                    } else {
                        violations.add(violation(sourceFile, throwStmt, title + advice));
                    }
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
        return ErrorType.EXCEPTION;
    }

    // if (e.getStatus() == 400) throw new InvalidCredentialsException(...): исключение уже разобрано, это известный исход
    private boolean isClassified(ThrowStmt throwStmt, CatchClause clause, String caught) {
        Node child = throwStmt;
        Node current = throwStmt.getParentNode().orElse(null);
        while (current != null && current != clause) {
            if (current instanceof IfStmt branch && branch.getThenStmt() == child
                    && branch.getCondition().findAll(NameExpr.class).stream()
                    .anyMatch(name -> name.getNameAsString().equals(caught))) {
                return true;
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    private boolean isBadInput(CatchClause clause) {
        Type type = clause.getParameter().getType();
        List<Type> caught = type.isUnionType() ? List.copyOf(type.asUnionType().getElements()) : List.of(type);
        return caught.stream().allMatch(element -> BAD_INPUT.contains(element.asString())
                || "ClassNotFoundException".equals(element.asString()) && isDirectClassLookup(clause))
                || ILLEGAL_ARGUMENT.equals(type.asString()) && isParsingTry(clause);
    }

    // При десериализации и загрузке плагинов в цепочке могут быть полезные вложенные причины.
    public boolean isDirectClassLookup(CatchClause clause) {
        if (!(clause.getParentNode().orElse(null) instanceof TryStmt attempt)
                || attempt.getTryBlock().getStatements().size() != 1) {
            return false;
        }
        List<MethodCallExpr> calls = attempt.getTryBlock().findAll(MethodCallExpr.class);
        return calls.size() == 1 && calls.get(0).getNameAsString().equals("forName")
                && calls.get(0).getScope().map(Object::toString)
                .filter(name -> name.equals("Class") || name.equals("java.lang.Class")).isPresent();
    }

    // try { groupType = RoleType.valueOf(strGroupType); } catch (IllegalArgumentException e): неверное значение
    // параметра, и новое исключение его называет
    private boolean isParsingTry(CatchClause clause) {
        return ValidationConversions.conversion(clause).filter(call -> isParse(call.getNameAsString())
                || call.getScope().filter(scope -> isParse(scope.toString())).isPresent()).isPresent();
    }

    private boolean numericInput(CatchClause clause) {
        return ValidationConversions.conversion(clause).filter(call -> switch (call.getNameAsString()) {
            case "parseDouble" -> MethodCalls.isStaticCallOn(call, "java.lang.Double");
            case "parseFloat" -> MethodCalls.isStaticCallOn(call, "java.lang.Float");
            case "parseInt" -> MethodCalls.isStaticCallOn(call, "java.lang.Integer");
            case "parseLong" -> MethodCalls.isStaticCallOn(call, "java.lang.Long");
            default -> false;
        }).isPresent();
    }

    // valueOf.apply(param): функция разбора передана параметром
    private boolean isParse(String name) {
        return PARSE_METHODS.contains(name) || name.startsWith(PARSE_PREFIX);
    }
}
