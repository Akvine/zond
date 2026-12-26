package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.SpringLookupContracts;
import ru.akvine.zond.rules.support.SpringRefreshUses;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringContainer;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Бин берется из ApplicationContext или BeanFactory вручную.
 * <p>
 * Это Service Locator вместо инверсии управления: класс сам ищет зависимости у контейнера, они не видны в
 * конструкторе, класс нельзя создать в тесте без контекста, а ошибка в имени или типе бина обнаружится при
 * вызове, а не при старте. Для всех случаев, ради которых обычно идут в контекст, у Spring есть внедрение:
 * новый экземпляр и необязательный бин - {@code ObjectProvider<T>}, выбор по имени - {@code Map<String, T>},
 * все реализации - {@code List<T>}.
 */
@Component
public class ManualBeanLookupRule extends AbstractRule implements ProjectRule {
    private static final String GET_BEAN = "getBean";
    private static final String BEAN = "Bean";
    private static final String MAIN = "main";
    private static final String GET_BEAN_ADVICE = "внедрите зависимость через конструктор; если нужен новый"
            + " экземпляр prototype-бина на каждый вызов либо бина может не быть - внедрите ObjectProvider<T>";
    private static final String ALL_BEANS_ADVICE = "внедрите List<T> либо Map<String, T> через конструктор -"
            + " Spring сам соберет в них все реализации";
    private static final String CREATION_ADVICE = "объект создается мимо контейнера, и зависимости в него"
            + " подставляются вручную; сделайте его бином (prototype, если нужен новый на каждый вызов) либо"
            + " передайте зависимости явно";

    // Совет зависит от того, что берут у контейнера
    private static final Map<String, String> LOOKUPS = Map.ofEntries(
            Map.entry(GET_BEAN, GET_BEAN_ADVICE),
            Map.entry("getBeanProvider", "внедрите ObjectProvider<T> через конструктор"),
            Map.entry("getBeansOfType", ALL_BEANS_ADVICE),
            Map.entry("getBeanNamesForType", ALL_BEANS_ADVICE),
            Map.entry("getBeansWithAnnotation", "дайте таким бинам общий интерфейс и внедрите List<T> либо"
                    + " соберите их при создании в BeanPostProcessor"),
            Map.entry("autowireBean", CREATION_ADVICE),
            Map.entry("createBean", CREATION_ADVICE),
            Map.entry("autowire", CREATION_ADVICE),
            Map.entry("initializeBean", CREATION_ADVICE),
            Map.entry("configureBean", CREATION_ADVICE));

    // event.getApplicationContext().getBean(...), context.getAutowireCapableBeanFactory().autowireBean(...)
    private static final Set<String> CONTAINER_GETTERS = Set.of(
            "getApplicationContext", "getAutowireCapableBeanFactory", "getBeanFactory", "getWebApplicationContext",
            "getRequiredWebApplicationContext");

    // applicationContext.getBean(...), beanFactory.getBean(...), ctx.getBean(...) - когда тип получателя неизвестен
    private static final Pattern CONTEXT_NAME = Pattern.compile(".*(context|beanfactory)$|^ctx$", Pattern.CASE_INSENSITIVE);

    @Override
    public String code() {
        return RuleCodes.MANUAL_BEAN_LOOKUP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет получение бинов вручную через ApplicationContext и BeanFactory: getBean(),"
                + " getBeansOfType(), autowireBean() и другие";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        SpringRefreshUses refresh = new SpringRefreshUses(sourceFiles);
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!LOOKUPS.containsKey(call.getNameAsString()) || call.getScope().filter(this::isContainer).isEmpty()
                        || TestClasses.isInside(call) || SpringContainer.isInsideInfrastructure(call)
                        || isInsideBeanFactoryMethod(call) || SpringLookupContracts.readsLocalDefinitions(call)
                        || SpringLookupContracts.resolvesDataSource(call) || refresh.registers(call)) {
                    continue;
                }
                findings.add(violation(source, call.getName(), message(call)));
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

    private boolean isContainer(Expression scope) {
        Expression receiver = Nodes.unwrap(scope);
        if (receiver.isMethodCallExpr()) {
            return CONTAINER_GETTERS.contains(receiver.asMethodCallExpr().getNameAsString());
        }
        // SpringContext.getBean(Foo.class) - статический доступ к контексту, сохраненному в поле класса
        if (isClassReference(receiver)) {
            String name = receiver.asNameExpr().getNameAsString();
            return ProjectDeclarations.of(receiver).find(name, receiver)
                    .map(SpringContainer::isHolder)
                    .orElseGet(() -> name.contains("Context") || name.contains("BeanFactory") || name.contains("Spring"));
        }
        return !SpringLookupContracts.unrelatedType(receiver)
                && LocalTypes.isAnyOf(receiver, SpringContainer.TYPES,
                        () -> CONTEXT_NAME.matcher(MethodCalls.receiverName(receiver)).matches());
    }

    // Имя с заглавной буквы, за которым не стоит переменная, - имя класса
    private boolean isClassReference(Expression receiver) {
        return receiver.isNameExpr()
                && Character.isUpperCase(receiver.asNameExpr().getNameAsString().charAt(0))
                && LocalTypes.findDeclaration(receiver).isEmpty();
    }

    // Метод с @Bean и main собирают приложение - им контейнер нужен по делу
    private boolean isInsideBeanFactoryMethod(MethodCallExpr call) {
        return call.findAncestor(MethodDeclaration.class)
                .filter(method -> Annotations.has(method, BEAN) || method.isStatic() && MAIN.equals(method.getNameAsString()))
                .isPresent();
    }

    private String message(MethodCallExpr call) {
        String name = call.getNameAsString();
        String advice = LOOKUPS.get(name);
        if (GET_BEAN.equals(name) && !call.getArguments().isEmpty()) {
            if (call.getArguments().size() > 1 && (call.getArgument(0).isClassExpr() || !call.getArgument(1).isClassExpr())) {
                advice = "для передачи аргументов при создании экземпляра рассмотрите фабрику"
                        + " либо ObjectProvider<T>.getObject(args)";
            } else if (isComputed(call.getArgument(0))) {
                advice = "для выбора реализации по имени внедрите Map<String, T> с именами бинов в качестве ключей";
            } else if (call.findAncestor(ClassOrInterfaceDeclaration.class)
                    .filter(type -> Annotations.has(type, "Entity") || Annotations.has(type, "JmixEntity")
                            || Annotations.has(type, "MappedSuperclass")).isPresent()) {
                advice = "рассмотрите перенос операции из сущности в сервис с внедрёнными зависимостями";
            }
        }
        return "'" + Nodes.text(call) + "' запрашивает бин у контейнера во время выполнения."
                + " Для инверсии управления " + advice;
    }

    private boolean isComputed(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        return !value.isStringLiteralExpr() && !value.isClassExpr() && !value.isFieldAccessExpr();
    }
}
