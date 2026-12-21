package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithExtends;
import com.github.javaparser.ast.nodeTypes.NodeWithImplements;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class LoggerWrongClassRule extends AbstractRule {
    private static final Set<String> CONFIGURATION = Set.of("setLevel", "getLevel", "getEffectiveLevel", "setAdditive",
            "isAdditive", "addAppender", "detachAppender", "getAppender", "removeAppender", "detachAndStopAllAppenders",
            "setUseParentHandlers", "addHandler", "removeHandler", "getHandlers");
    private static final String GET_LOGGER = "getLogger";
    private static final Set<String> LOGGER_FACTORIES = Set.of("LoggerFactory", "LogManager", "Logger");

    @Override
    public String code() {
        return RuleCodes.LOGGER_WRONG_CLASS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет логгер, созданный с именем чужого класса";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (call.getArguments().isEmpty() || !createsLogger(call)) {
                continue;
            }
            Expression category = call.getArgument(0);
            if (category instanceof MethodCallExpr name && name.getArguments().isEmpty()
                    && name.getNameAsString().equals("getName")) {
                category = name.getScope().orElse(null);
            }
            if (category instanceof ClassExpr classExpr) {
                Set<String> enclosing = enclosingTypeNames(call);
                String loggerClass = LocalTypes.typeName(classExpr.getType());
                if (!enclosing.isEmpty() && !enclosing.contains(loggerClass) && !onlyConfiguresCategory(call)) {
                    violations.add(violation(sourceFile, call,
                            "Логгер использует категорию '" + loggerClass + "' другого класса. "
                                    + "Проверьте, нужна ли общая категория. Для отдельной настройки уровня "
                                    + "логирования укажите текущий класс"));
                }
            }
        }
        return violations;
    }

    private boolean onlyConfiguresCategory(MethodCallExpr creation) {
        Node value = creation;
        while (value.getParentNode().orElse(null) instanceof CastExpr
                || value.getParentNode().orElse(null) instanceof Expression parent && parent.isEnclosedExpr()) {
            value = value.getParentNode().orElseThrow();
        }
        Node owner = value.getParentNode().orElse(null);
        if (owner instanceof MethodCallExpr call) {
            return call.getScope().orElse(null) == value && CONFIGURATION.contains(call.getNameAsString());
        }
        if (!(owner instanceof VariableDeclarator variable)) {
            return false;
        }
        Node method = Nodes.enclosingCallable(variable).orElse(null);
        if (method == null) {
            return false;
        }
        boolean configured = false;
        for (NameExpr use : method.findAll(NameExpr.class)) {
            if (!use.getNameAsString().equals(variable.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != variable) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr action)
                    || action.getScope().orElse(null) != use || !CONFIGURATION.contains(action.getNameAsString())) {
                return false;
            }
            configured = true;
        }
        return configured;
    }

    public boolean createsLogger(MethodCallExpr call) {
        if (GET_LOGGER.equals(call.getNameAsString())) {
            return call.getScope().map(MethodCalls::receiverName).filter(LOGGER_FACTORIES::contains).isPresent();
        }
        if (!"getLog".equals(call.getNameAsString()) || call.findAncestor(FieldDeclaration.class).isEmpty()) {
            return false;
        }
        String factory = "org.apache.commons.logging.LogFactory";
        if (call.getScope().isEmpty()) {
            return call.findCompilationUnit().filter(unit -> unit.getImports().stream().anyMatch(item ->
                    item.isStatic() && item.getNameAsString().equals(factory + ".getLog")))
                    .filter(unit -> unit.findAll(MethodDeclaration.class).stream()
                            .noneMatch(method -> method.getNameAsString().equals("getLog"))).isPresent();
        }
        Expression scope = call.getScope().get();
        return factory.equals(scope.toString()) || scope.isNameExpr()
                && scope.asNameExpr().getNameAsString().equals("LogFactory")
                && LocalTypes.findDeclaration(scope).isEmpty()
                && LibraryTypes.imported(scope, factory, "LogFactory");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    // Сам класс и все внешние по отношению к нему
    private Set<String> enclosingTypeNames(Node node) {
        Set<String> names = new HashSet<>();
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> type) {
                names.add(type.getNameAsString());
                // Единая категория для реализаций интерфейса или семейства подклассов.
                if (type instanceof NodeWithImplements<?> implementation) {
                    implementation.getImplementedTypes().forEach(parent -> names.add(parent.getNameAsString()));
                }
                if (type instanceof NodeWithExtends<?> extension) {
                    extension.getExtendedTypes().forEach(parent -> names.add(parent.getNameAsString()));
                }
            }
            current = current.getParentNode().orElse(null);
        }
        return names;
    }
}
