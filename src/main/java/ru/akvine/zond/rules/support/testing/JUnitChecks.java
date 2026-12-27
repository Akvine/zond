package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Один проход по методам модуля для проверок JUnit. */
public final class JUnitChecks {
    public enum Kind {
        LIFECYCLE, SOURCE, FACTORY, REPEATS, NULL_VALUE, TIMEOUT, COMPETING, DYNAMIC, VALUES, EMPTY_VALUE
    }

    public record Finding(MethodDeclaration method, String detail) {
    }

    private static final Set<String> LEGACY = Set.of("Before", "After", "BeforeClass", "AfterClass");
    private static final Set<String> JUPITER = Set.of("BeforeEach", "AfterEach", "BeforeAll", "AfterAll");
    private static final Set<String> LAUNCHERS =
            Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestTemplate", "TestFactory");
    private static final Set<String> VALUE = Set.of("value");
    private static final Set<String> THRESHOLD = Set.of("failureThreshold");
    private static final Set<String> SCALARS = Set.of("String", "Integer", "Boolean", "Long", "Float",
            "Double", "Short", "Byte", "Character", "Void", "UUID", "BigInteger", "BigDecimal");

    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);
    private final JUnitSettings settings;

    private JUnitChecks(ScanContext context) {
        settings = JUnitSettings.read(context);
        for (SourceFile source : context.sources()) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                if (!method.getAnnotations().isEmpty()
                        && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner) {
                    check(owner, method);
                }
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        JUnitChecks result = context.indexes().module(JUnitChecks.class, () -> new JUnitChecks(context));
        for (Finding finding : result.findings.getOrDefault(kind, List.of())) {
            scan.reportAt(finding.method(), finding.detail());
        }
    }

    private void check(TypeDeclaration<?> owner, MethodDeclaration method) {
        Set<String> annotations = Annotations.names(method);
        boolean legacy = annotations.stream().anyMatch(LEGACY::contains);
        boolean jupiter = annotations.stream().anyMatch(JUPITER::contains);
        int launchers = (int) annotations.stream().filter(LAUNCHERS::contains).count();
        if (!legacy && !jupiter && launchers == 0) {
            return;
        }
        BiConsumer<Kind, String> report = (kind, message) -> findings.computeIfAbsent(kind, key -> new ArrayList<>())
                .add(new Finding(method, message));
        if (legacy || jupiter) {
            lifecycle(method, owner, legacy ? LEGACY : JUPITER, legacy, report);
        }
        if (launchers == 0) {
            return;
        }
        JUnitEngine engine = JUnitEngine.test(method);
        if (engine == JUnitEngine.LEGACY || engine == JUnitEngine.OTHER) {
            return;
        }
        if (launchers > 1 && distinctLaunchers(method) > 1) {
            report.accept(Kind.COMPETING, "Jupiter обнаружит несколько точек входа. Оставьте одну аннотацию запуска, "
                    + "например @ParameterizedTest без дополнительной @Test.");
            return;
        }
        if (annotations.contains("TestFactory") && invalidDynamic(method)) {
            report.accept(Kind.DYNAMIC, "Верните DynamicNode или поддерживаемый контейнер динамических тестов.");
        }
        if (annotations.contains("RepeatedTest")) {
            AnnotationExpr tag = Annotations.findEffective(method, Set.of("RepeatedTest")).orElseThrow();
            Long repetitions = number(tag, VALUE);
            Long threshold = number(tag, THRESHOLD);
            if (repetitions != null && repetitions <= 0 || threshold != null && (threshold <= 0
                    || repetitions != null && threshold >= repetitions && threshold != Integer.MAX_VALUE)) {
                report.accept(Kind.REPEATS, "Количество повторов должно быть положительным. Явный порог ошибок "
                        + "должен быть положительным и меньше количества повторов.");
            }
        }
        if (annotations.contains("ParameterizedTest")) {
            JUnitArguments.inspect(settings, owner, method, annotations, report);
        }
        if (annotations.contains("Timeout")) {
            Annotations.findEffective(method, Set.of("Timeout"))
                    .filter(tag -> JUnitEngine.of(tag) != JUnitEngine.OTHER)
                    .map(tag -> number(tag, VALUE)).filter(duration -> duration <= 0)
                    .ifPresent(duration -> report.accept(Kind.TIMEOUT, "Укажите ненулевой положительный тайм-аут."));
        }
    }

    // @ParameterizedTest и @RepeatedTest сами являются составными аннотациями @TestTemplate.
    private static int distinctLaunchers(MethodDeclaration method) {
        int count = 0;
        for (AnnotationExpr annotation : method.getAnnotations()) {
            if (LAUNCHERS.contains(annotation.getName().getIdentifier())
                    || ProjectDeclarations.of(method).metaAnnotations(annotation).stream()
                    .anyMatch(tag -> LAUNCHERS.contains(tag.getName().getIdentifier()))) {
                count++;
            }
        }
        return count;
    }

    private void lifecycle(MethodDeclaration method, TypeDeclaration<?> owner, Set<String> names, boolean legacy,
                           BiConsumer<Kind, String> report) {
        AnnotationExpr tag = Annotations.findEffective(method, names).orElseThrow();
        JUnitEngine engine = JUnitEngine.of(tag);
        if (engine == JUnitEngine.OTHER || legacy && JUnitEngine.customRunner(owner)) {
            return;
        }
        String name = tag.getName().getIdentifier();
        boolean once = name.endsWith("Class") || name.endsWith("All");
        if (legacy && (!method.isPublic() || !method.getParameters().isEmpty())) {
            report.accept(Kind.LIFECYCLE, "JUnit 4 ожидает public void без аргументов для @" + name + ".");
        } else if (!method.getType().isVoidType()) {
            report.accept(Kind.LIFECYCLE, "Метод @" + name + " должен возвращать void.");
        } else if (!once && method.isStatic()) {
            report.accept(Kind.LIFECYCLE, "Уберите static у метода @" + name + ", который вызывается для каждого теста.");
        } else if (once && !method.isStatic() && (legacy || !settings.shared(owner))) {
            report.accept(Kind.LIFECYCLE, "Для @" + name + " нужен static"
                    + (legacy ? "." : " или режим @TestInstance(PER_CLASS). Проверьте также параметры запуска."));
        }
    }

    private static Long number(AnnotationExpr tag, Set<String> keys) {
        List<Expression> values = AnnotationValues.expressions(tag, keys);
        if (values.size() == 1 && ConstantValues.evaluate(values.getFirst()).orElse(null) instanceof Number number) {
            return number.longValue();
        }
        return null;
    }

    private static boolean invalidDynamic(MethodDeclaration method) {
        if (method.getType().isVoidType() || method.getType().isPrimitiveType()) {
            return true;
        }
        if (!method.getType().isClassOrInterfaceType()) {
            return false;
        }
        String name = method.getType().asClassOrInterfaceType().getNameAsString();
        if (SCALARS.contains(name)) {
            return true;
        }
        return method.getType().asClassOrInterfaceType().getTypeArguments()
                .filter(types -> types.size() == 1 && types.get(0).isClassOrInterfaceType())
                .filter(types -> SCALARS.contains(types.get(0).asClassOrInterfaceType().getNameAsString()))
                .isPresent();
    }
}
