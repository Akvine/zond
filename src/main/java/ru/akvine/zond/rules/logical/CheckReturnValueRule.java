package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ReturnContracts;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class CheckReturnValueRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.CHECK_RETURN_VALUE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет контракты @CheckReturnValue и использование результатов методов и конструкторов";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        List<Violation> violations = new ArrayList<>();
        Set<String> methods = new HashSet<>();
        Set<String> constructors = new HashSet<>();
        for (SourceFile file : files) {
            collectContracts(file, methods, constructors, violations);
        }
        if (methods.isEmpty() && constructors.isEmpty()) {
            return violations;
        }
        CallGraph graph = methods.isEmpty() ? null : CallGraph.of(files);
        for (SourceFile file : files) {
            for (ExpressionStmt statement : file.nodesOf(ExpressionStmt.class)) {
                if (statement.getExpression() instanceof ObjectCreationExpr creation
                        && constructors.contains(creation.getType().getNameAsString())
                        && discarded(statement) && ReturnContracts.requiresResult(creation)) {
                    violations.add(ignored(file, creation));
                } else if (statement.getExpression() instanceof MethodCallExpr call && graph != null
                        && methods.contains(call.getNameAsString()) && discarded(statement)
                        && ReturnContracts.checkedCall(call, graph)) {
                    violations.add(ignored(file, call));
                }
            }
            for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
                if (methods.contains(reference.getIdentifier()) && ReturnContracts.discardedReference(reference)) {
                    violations.add(ignored(file, reference));
                }
            }
        }
        return violations;
    }

    public void collectContracts(SourceFile file, Set<String> methods, Set<String> constructors,
                                 List<Violation> violations) {
        for (TypeDeclaration<?> type : file.nodesOf(TypeDeclaration.class)) {
            if (ReturnContracts.conflict(TestClasses.annotationNames(type))) {
                violations.add(conflict(file, type));
            } else if (ReturnContracts.checked(type)) {
                constructors.add(type.getNameAsString());
            }
        }
        for (ConstructorDeclaration constructor : file.nodesOf(ConstructorDeclaration.class)) {
            if (ReturnContracts.conflict(TestClasses.annotationNames(constructor))) {
                violations.add(conflict(file, constructor));
            } else if (ReturnContracts.requiresResult(constructor)) {
                constructors.add(constructor.getNameAsString());
            }
        }
        for (MethodDeclaration method : file.nodesOf(MethodDeclaration.class)) {
            Set<String> annotations = TestClasses.annotationNames(method);
            if (ReturnContracts.conflict(annotations)) {
                violations.add(conflict(file, method));
            } else if (ReturnContracts.noResult(method)) {
                if (annotations.contains(ReturnContracts.CHECK) || annotations.contains(ReturnContracts.IGNORE)) {
                    violations.add(violation(file, method, "Метод '" + method.getNameAsString()
                            + "' возвращает " + method.getType() + ". Уберите аннотацию проверки результата"));
                }
            } else if (requiresResult(method)) {
                methods.add(method.getNameAsString());
            }
        }
    }

    public Violation conflict(SourceFile file, Node declaration) {
        return violation(file, declaration, "Аннотации @CheckReturnValue и @CanIgnoreReturnValue противоречат друг другу");
    }

    public Violation ignored(SourceFile file, Node expression) {
        return violation(file, expression, "Результат '" + expression + "' отброшен вопреки контракту @CheckReturnValue");
    }

    public static boolean requiresResult(MethodDeclaration method) {
        return ReturnContracts.requiresResult(method);
    }

    public static boolean discarded(ExpressionStmt statement) {
        Node parent = statement.getParentNode().orElse(null);
        if (parent instanceof LambdaExpr lambda) {
            return ReturnContracts.discardsResult(lambda);
        }
        return !(parent instanceof SwitchEntry entry && entry.getParentNode().orElse(null) instanceof SwitchExpr);
    }
}
