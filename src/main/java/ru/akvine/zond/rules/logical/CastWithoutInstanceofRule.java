package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.regex.Pattern;

@Component
public class CastWithoutInstanceofRule extends AbstractRule implements ProjectRule {
    private static final String OBJECT = "Object";
    private static final String EQUALS = "equals";
    private static final String OVERRIDE = "Override";
    private static final String CLASS = "Class";

    // (T) value: параметр типа проверить через instanceof нельзя
    private static final Pattern TYPE_PARAMETER = Pattern.compile("^[A-Z]$");

    @Override
    public String code() {
        return RuleCodes.CAST_WITHOUT_INSTANCEOF_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет приведение Object к конкретному типу без проверки instanceof";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        ProjectClasses classes = ProjectClasses.of(files);
        return files.stream().flatMap(sourceFile -> check(sourceFile, classes).stream()).toList();
    }

    private List<Violation> check(SourceFile sourceFile, ProjectClasses classes) {
        return sourceFile.nodesOf(CastExpr.class).stream()
                .filter(cast -> cast.getType().isClassOrInterfaceType()
                        && !TYPE_PARAMETER.matcher(cast.getType().asClassOrInterfaceType().getNameAsString()).matches())
                .filter(cast -> Nodes.unwrap(cast.getExpression()).isNameExpr())
                .filter(cast -> LocalTypes.typeOf(cast.getExpression()).filter(OBJECT::equals).isPresent())
                .filter(cast -> !TestClasses.isInside(cast))
                .filter(cast -> !isDeclaredType(cast) && !isFrameworkMessage(cast)
                        && !CastOrigins.checkedElements(cast) && !CastChecks.checked(cast, classes)
                        && !SpringReactiveAdapters.accepts(cast) && !ReflectiveReturnCast.checked(cast))
                .map(cast -> describe(sourceFile, cast))
                .toList();
    }

    private Violation describe(SourceFile file, CastExpr cast) {
        if (JmixCastContracts.homogeneousSave(cast)) {
            return violation(file, cast, "В локальный SaveContext добавляются только объекты " + cast.getType()
                    + ". Приведение безопасно для этих записей. Если обработчики сохранения дополняют контекст,"
                    + " проверьте тип добавленных сущностей.").withLevel(ErrorLevel.INFO).withConfidence(Confidence.SUSPICION);
        }
        String selection = JmixCastContracts.selectedDateField(cast).orElse(null);
        if (selection != null) {
            return violation(file, cast, "При выборе " + selection + " значение поля Jmix приводится к Date."
                    + " Проверьте, что при смене типа компонент уже заменён и возвращает java.util.Date.")
                    .withLevel(ErrorLevel.INFO).withConfidence(Confidence.SUSPICION);
        }
        return violation(file, cast, "Приведение '" + cast + "' без проверки типа может вызвать ClassCastException."
                + " Проверьте совместимость с " + cast.getType() + " через instanceof.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    /**
     * decode(Channel channel, SocketAddress address, Object msg) с @Override в декодере Netty: тип сообщения
     * задает конвейер, который собирает сам проект, а сигнатуру - фреймворк. В equals(Object) тип приходит
     * от кого угодно, и проверка там нужна
     */
    private boolean isFrameworkMessage(CastExpr cast) {
        String name = Nodes.unwrap(cast.getExpression()).asNameExpr().getNameAsString();
        return Nodes.enclosingCallable(cast)
                .filter(callable -> callable instanceof MethodDeclaration)
                .map(callable -> (MethodDeclaration) callable)
                .filter(method -> !EQUALS.equals(method.getNameAsString()) && method.isAnnotationPresent(OVERRIDE))
                .filter(method -> method.getParameters().stream()
                        .anyMatch(parameter -> parameter.getNameAsString().equals(name)
                                && OBJECT.equals(LocalTypes.typeName(parameter.getType()))))
                .isPresent();
    }

    // Типовой контракт стратегии с Class<Boolean> getType().
    private boolean isDeclaredType(CastExpr cast) {
        String target = cast.getType().asClassOrInterfaceType().getNameAsString();
        return cast.findAncestor(ClassOrInterfaceDeclaration.class).stream()
                .flatMap(type -> type.getMethods().stream())
                .map(MethodDeclaration::getType)
                .filter(Type::isClassOrInterfaceType)
                .map(Type::asClassOrInterfaceType)
                .filter(type -> CLASS.equals(type.getNameAsString()))
                .flatMap(type -> type.getTypeArguments().stream().flatMap(List::stream))
                .anyMatch(argument -> LocalTypes.typeName(argument).equals(target));
    }
}
