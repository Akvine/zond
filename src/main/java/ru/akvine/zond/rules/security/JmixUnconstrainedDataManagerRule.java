package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Jmix;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * UnconstrainedDataManager в коде, которым пользователь управляет напрямую: в экране или REST-контроллере.
 * Создание пустого DTO через create(Class) само по себе не обращается к хранилищу.
 */
@Component
public class JmixUnconstrainedDataManagerRule extends AbstractRule {
    private static final Set<String> FACING_ANNOTATIONS = Set.of(
            "ViewController", "UiController", "RestController", "Controller");
    // Экраны Jmix 2 (Flow UI) и Jmix 1 (классический UI)
    private static final Pattern VIEW_TYPE = Pattern.compile(
            "^(Standard(List|Detail|Main)?View|StandardLookup|StandardEditor|MasterDetailScreen|Screen|ScreenFragment|Fragment)$");
    private static final String UNCONSTRAINED = "unconstrained";

    @Override
    public String code() {
        return RuleCodes.JMIX_UNCONSTRAINED_DATA_MANAGER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует экраны и контроллеры Jmix и ищет работу с данными в обход прав доступа (UnconstrainedDataManager)";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            if (!isUserFacing(type)) {
                continue;
            }
            List<Node> usages = new ArrayList<>();
            type.findAll(ClassOrInterfaceType.class).stream()
                    .filter(used -> Jmix.UNCONSTRAINED_DATA_MANAGER.equals(used.getNameAsString()))
                    .filter(used -> !onlyCreatesObjects(type, used))
                    .forEach(usages::add);
            type.findAll(MethodCallExpr.class).stream()
                    .filter(call -> UNCONSTRAINED.equals(call.getNameAsString()) && call.getArguments().isEmpty())
                    .filter(call -> call.getScope().filter(Jmix::isDataManager).isPresent())
                    .filter(call -> !createsObject(call))
                    .forEach(usages::add);
            // Одного сообщения на класс достаточно: причина и исправление одни и те же
            usages.stream().findFirst().ifPresent(usage -> violations.add(violation(sourceFile, usage,
                    "В '" + type.getNameAsString() + "' используется UnconstrainedDataManager."
                            + " При чтении и записи он обходит ограничения доступа Jmix."
                            + " Проверьте авторизацию этих операций или используйте обычный DataManager.")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    private boolean onlyCreatesObjects(ClassOrInterfaceDeclaration type, ClassOrInterfaceType used) {
        if (!(used.getParentNode().orElse(null) instanceof VariableDeclarator manager)
                || !(manager.getParentNode().orElse(null) instanceof FieldDeclaration field) || !field.isPrivate()) {
            return false;
        }
        boolean found = false;
        for (Expression reference : type.findAll(Expression.class, node -> node.isNameExpr() || node.isFieldAccessExpr())) {
            if (LocalTypes.findDeclaration(reference).orElse(null) == manager) {
                if (!createsObject(reference)) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    private boolean createsObject(Expression manager) {
        return manager.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == manager && "create".equals(call.getNameAsString())
                && call.getArguments().size() == 1 && call.getArgument(0).isClassExpr();
    }

    private boolean isUserFacing(ClassOrInterfaceDeclaration type) {
        return Annotations.hasAny(type, FACING_ANNOTATIONS)
                || type.getExtendedTypes().stream().anyMatch(parent -> VIEW_TYPE.matcher(parent.getNameAsString()).matches());
    }
}
