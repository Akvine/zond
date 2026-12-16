package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class ThreadConfinedStringBufferRule extends AbstractRule {
    private static final String STRING_BUFFER = "java.lang.StringBuffer";
    private static final Set<String> MUTATORS = Set.of("append", "appendCodePoint", "insert", "replace",
            "delete", "deleteCharAt", "reverse", "setCharAt", "setLength", "ensureCapacity", "trimToSize");
    private static final Set<String> READS = Set.of("toString", "length", "capacity", "charAt", "indexOf",
            "lastIndexOf", "substring", "subSequence", "codePointAt", "codePointBefore", "codePointCount",
            "offsetByCodePoints", "getChars", "isEmpty");

    @Override
    public String code() {
        return RuleCodes.THREAD_CONFINED_STRING_BUFFER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет синхронизированные буферы строк, которые используются только локально";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (VariableDeclarator variable : sourceFile.nodesOf(VariableDeclarator.class)) {
            if (!(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                    || !(variable.getInitializer().map(Nodes::unwrap).orElse(null) instanceof ObjectCreationExpr creation)
                    || !LibraryTypes.isType(creation.getType(), STRING_BUFFER)
                    || !variable.getType().isVarType() && !LibraryTypes.isType(variable.getType(), STRING_BUFFER)) {
                continue;
            }
            Node owner = Nodes.enclosingCallable(variable).orElse(null);
            if (owner != null && usedOnlyLocally(owner, variable, variable.getNameAsString(), false)) {
                violations.add(violation(sourceFile, variable, "Локальный StringBuffer '"
                        + variable.getNameAsString() + "' не передаётся наружу. StringBuilder позволит обойтись"
                        + " без синхронизации при сборке строки"));
            }
        }
        checkAppendHelpers(sourceFile, violations);
        return violations;
    }

    // В публичной сигнатуре нельзя безусловно заменять тип. Клиенты могут полагаться
    // на синхронизацию буфера и на бинарную совместимость со старой версией библиотеки.
    public void checkAppendHelpers(SourceFile file, List<Violation> violations) {
        for (MethodDeclaration method : file.nodesOf(MethodDeclaration.class)) {
            if (!method.isPublic() || !method.isStatic() || !method.getType().isVoidType()
                    || method.getParameters().isEmpty() || method.getBody().isEmpty()
                    || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
                continue;
            }
            Parameter output = method.getParameter(0);
            if (!LibraryTypes.isType(output.getType(), STRING_BUFFER) || output.isVarArgs()
                    || !usedOnlyLocally(method, output, output.getNameAsString(), true)
                    || hasAlternative(owner, method)) {
                continue;
            }
            violations.add(violation(file, output, "Метод только дописывает данные в переданный StringBuffer. "
                    + "Для однопоточных клиентов можно добавить перегрузку со StringBuilder,"
                    + " сохранив существующую сигнатуру").withConfidence(Confidence.SUSPICION));
        }
    }

    public boolean hasAlternative(TypeDeclaration<?> owner, MethodDeclaration method) {
        return owner.getMethodsByName(method.getNameAsString()).stream()
                .filter(other -> other != method && other.getParameters().size() == method.getParameters().size())
                .map(other -> other.getParameter(0).getType())
                .anyMatch(type -> LibraryTypes.isType(type, "java.lang.StringBuilder")
                        || LibraryTypes.isType(type, "java.lang.Appendable"));
    }

    public boolean usedOnlyLocally(Node owner, Node declaration, String name, boolean appendOnly) {
        boolean written = false;
        for (MethodReferenceExpr reference : owner.findAll(MethodReferenceExpr.class)) {
            if (reference.getScope().isTypeExpr()
                    && name.equals(reference.getScope().asTypeExpr().getType().asString())) {
                return false;
            }
        }
        for (NameExpr use : owner.findAll(NameExpr.class)) {
            if (!name.equals(use.getNameAsString())) {
                continue;
            }
            if (captured(use, owner)) {
                return false;
            }
            if (LocalTypes.findDeclaration(use).orElse(null) != declaration) {
                continue;
            }
            if (!localUse(use, appendOnly)) {
                return false;
            }
            if (use.getParentNode().orElse(null) instanceof MethodCallExpr call
                    && MUTATORS.contains(call.getNameAsString())) {
                written = true;
            }
        }
        return written;
    }

    public boolean captured(NameExpr use, Node owner) {
        for (Node node = use.getParentNode().orElse(null); node != null && node != owner;
             node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr || node instanceof CallableDeclaration<?>
                    || node instanceof TypeDeclaration<?> || node instanceof ObjectCreationExpr anonymous
                    && anonymous.getAnonymousClassBody().isPresent()) {
                return true;
            }
        }
        return false;
    }

    public boolean localUse(Expression value, boolean appendOnly) {
        Node parent = value.getParentNode().orElse(null);
        while (parent instanceof MethodCallExpr call && call.getScope().orElse(null) == value) {
            String method = call.getNameAsString();
            if (appendOnly && !method.equals("append")) {
                return false;
            }
            if (READS.contains(method)) {
                return true;
            }
            if (!MUTATORS.contains(method)) {
                return false;
            }
            value = call;
            parent = call.getParentNode().orElse(null);
            if (parent instanceof ExpressionStmt) {
                return true;
            }
        }
        return !appendOnly && parent instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                && LibraryTypes.isType(copy.getType(), "java.lang.String");
    }
}
