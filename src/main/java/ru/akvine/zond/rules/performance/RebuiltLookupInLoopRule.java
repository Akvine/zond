package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

@Component
public class RebuiltLookupInLoopRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.REBUILT_LOOKUP_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное построение копии коллекции или карты ради одного поиска в цикле";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr lookup : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (lookup.getScope().isEmpty() || lookup.getArguments().size() != 1
                    || !(Nodes.unwrap(lookup.getScope().get()) instanceof ObjectCreationExpr copy)
                    || copy.getArguments().size() != 1 || copy.getAnonymousClassBody().isPresent()
                    || TestClasses.isInside(lookup)) {
                continue;
            }
            Expression source = Nodes.unwrap(copy.getArgument(0));
            if (isCopyForLookup(lookup, copy, source) && LinearSources.repeatedSource(lookup, source).isPresent()
                    && isLibraryCopy(copy)) {
                violations.add(violation(sourceFile, copy,
                        "'" + Nodes.text(copy) + "' строится на каждом шаге ради одного " + lookup.getNameAsString()
                                + "(). Для N запросов к M элементам копирование требует O(N×M) работы."
                                + " Если данные стабильны, подготовьте структуру один раз перед циклом."
                                + " При изменениях поддерживайте индекс в актуальном состоянии"));
            }
        }
        return violations;
    }

    private boolean isLibraryCopy(ObjectCreationExpr copy) {
        String name = copy.getType().getNameAsString();
        if (copy.getType().getScope().isPresent()) {
            return copy.getType().getNameWithScope().equals("java.util." + name);
        }
        return copy.findCompilationUnit()
                .filter(unit -> unit.getImports().stream().noneMatch(item -> item.getNameAsString().endsWith("." + name)
                        && !item.getNameAsString().equals("java.util." + name)))
                .filter(unit -> unit.findFirst(TypeDeclaration.class, type -> type.getNameAsString().equals(name)).isEmpty())
                .isPresent();
    }

    private boolean isCopyForLookup(MethodCallExpr lookup, ObjectCreationExpr copy, Expression source) {
        String method = lookup.getNameAsString();
        String type = copy.getType().getNameWithScope();
        if (type.startsWith("java.util.")) {
            type = type.substring("java.util.".length());
        }
        return switch (type) {
            case "HashSet", "LinkedHashSet" -> method.equals("contains") && LinearSources.isCollection(source);
            case "ArrayList", "LinkedList" -> (method.equals("get") || method.equals("contains")
                    || method.equals("indexOf") || method.equals("lastIndexOf")) && LinearSources.isCollection(source);
            case "HashMap", "LinkedHashMap" -> (method.equals("get") || method.equals("containsKey"))
                    && LinearSources.isMap(source);
            default -> false;
        };
    }
}
