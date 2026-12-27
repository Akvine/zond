package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.List;
import java.util.Set;

@Component
public class SilentFileWriteFailureRule extends EnterpriseRule {
    private static final Set<String> TYPES = Set.of("PrintWriter", "PrintStream");
    private static final Set<String> OUTPUT = Set.of("write", "writeBytes", "print", "println", "append", "printf", "format");

    public SilentFileWriteFailureRule() {
        super(RuleCodes.SILENT_FILE_WRITE_FAILURE_RULE_CODE,
                "Успех записи в файл сообщается без проверки ошибок PrintWriter или PrintStream",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        if (!ProjectWords.hasAny(scan.context().sources(), TYPES)) {
            return;
        }
        scan.context().sources().forEach(file -> file.nodesOf(ObjectCreationExpr.class).stream()
                .filter(this::fileOutput).filter(writer -> !TestClasses.isInside(writer))
                .forEach(writer -> Evidence.method(writer).filter(method -> !ConstantValues.isUnreachable(writer, method))
                        .ifPresent(method -> inspect(scan, method, writer))));
    }

    private boolean fileOutput(ObjectCreationExpr writer) {
        String type = writer.getType().getNameAsString();
        if (!TYPES.contains(type) || writer.getArguments().isEmpty()
                || !LibraryTypes.compatible(writer, type, "java.io." + type)) {
            return false;
        }
        Expression sink = LocalTypes.initialExpression(writer.getArgument(0));
        if (sink instanceof MethodCallExpr call) {
            return Evidence.named(call, "newBufferedWriter", "newOutputStream") && Evidence.receiver(call).equals("Files");
        }
        return Set.of("File", "String", "FileOutputStream", "FileWriter").contains(LocalTypes.typeOf(sink).orElse(""));
    }

    private void inspect(Review scan, MethodDeclaration method, ObjectCreationExpr writer) {
        ValueOrigins values = new ValueOrigins(method);
        List<MethodCallExpr> uses = method.findAll(MethodCallExpr.class).stream()
                .filter(call -> !Nodes.isInNestedScope(call, method) && !ConstantValues.isUnreachable(call, method))
                .filter(call -> call.getScope().filter(scope -> values.source(scope) == writer).isPresent()).toList();
        for (MethodCallExpr write : uses) {
            if (OUTPUT.contains(write.getNameAsString()) && reportsUncheckedSuccess(method, write, uses)) {
                scan.report(write, "При ошибке записи " + writer.getType().getNameAsString()
                        + " выставляет флаг. Проверьте checkError() до сообщения об успехе или используйте Writer, "
                        + "который передаёт IOException вызывающему коду");
                return;
            }
        }
    }

    private boolean reportsUncheckedSuccess(MethodDeclaration method, MethodCallExpr write, List<MethodCallExpr> uses) {
        return method.findAll(ReturnStmt.class).stream().anyMatch(exit ->
                exit.getExpression().flatMap(ConstantValues::condition).orElse(false)
                        && unchecked(method, write, uses, exit))
                || Evidence.inside(method).anyMatch(commit ->
                Evidence.named(commit, "markComplete", "markSent", "markExported", "markSuccessful")
                        && unchecked(method, write, uses, commit));
    }

    private boolean unchecked(MethodDeclaration method, MethodCallExpr write, List<MethodCallExpr> uses, Node success) {
        return Evidence.before(write, success) && !Nodes.isInNestedScope(success, method)
                && !Branches.areExclusive(write, success) && !ConstantValues.isUnreachable(success, method)
                && uses.stream().noneMatch(check -> Evidence.named(check, "checkError") && !Evidence.discarded(check)
                && Evidence.before(write, check) && Evidence.before(check, success)
                && !Branches.areExclusive(write, check) && !Branches.areExclusive(check, success));
    }
}
