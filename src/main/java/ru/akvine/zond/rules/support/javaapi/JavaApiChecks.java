package ru.akvine.zond.rules.support.javaapi;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.files.JavaCompilation;
import ru.akvine.zond.rules.files.JavaVersions;
import ru.akvine.zond.rules.support.javaapi.JdkInvocation.Selection;

import java.util.ArrayList;
import java.util.List;

/** Правила одного модуля разделяют обход. Таблицы типов и перегрузок выражений живут лишь до конца файла. */
public final class JavaApiChecks {
    public enum Kind {
        ASSIGNMENT, INVOCATION, RELEASE
    }

    public record Finding(Kind kind, SourceFile file, Node site, String message) {}

    private final List<Finding> findings;

    public JavaApiChecks(ScanContext context) {
        JavaVersions versions = JavaVersions.of(context);
        List<Finding> result = new ArrayList<>();
        try (ReleaseArchive archive = new ReleaseArchive()) {
            for (SourceFile source : context.sources()) {
                JavaCompilation build = versions.forSource(source.path());
                int release = build.release().declared() ? build.release().value() : build.toolchain().value();
                ReleaseSymbols symbols = release == 0 || TestPaths.isTest(source.path()) ? null : archive.symbols(release);
                new Inspection(source, build.runtime(), symbols, result).scan();
            }
        }
        findings = List.copyOf(result);
    }

    public static JavaApiChecks of(ScanContext context) {
        return context.indexes().module(JavaApiChecks.class, () -> new JavaApiChecks(context));
    }

    public List<Finding> findings(Kind kind) {
        return findings.stream().filter(finding -> finding.kind() == kind).toList();
    }

    public static final class Inspection implements JdkExpressions.Calls {
        private final SourceFile source;
        private final List<Finding> result;
        private final JdkExpressions types;
        private final boolean inspectCalls;
        private final ReleaseSymbols symbols;

        public Inspection(SourceFile source, int target, ReleaseSymbols symbols, List<Finding> result) {
            this.source = source;
            this.symbols = symbols;
            this.result = result;
            types = new JdkExpressions(source.unit(), this);
            inspectCalls = target <= Runtime.version().feature() && source.nodesOf(AnnotationExpr.class).stream()
                    .noneMatch(item -> item.getName().getIdentifier().equals("ExtensionMethod"));
        }

        public void scan() {
            for (VariableDeclarator variable : source.nodesOf(VariableDeclarator.class)) {
                if (variable.getInitializer().isPresent()) {
                    assignment(variable.getInitializer().get(), types.written(variable.getType()), "Инициализация");
                }
            }
            for (AssignExpr write : source.nodesOf(AssignExpr.class)) {
                if (write.getOperator() == AssignExpr.Operator.ASSIGN) {
                    assignment(write.getValue(), types.value(write.getTarget()), "Присваивание");
                }
            }
            for (ReturnStmt exit : source.nodesOf(ReturnStmt.class)) {
                checkReturn(exit);
            }
            if (symbols != null) {
                checkRelease();
            }
            if (inspectCalls) {
                for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                    types.value(call);
                }
                for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
                    types.value(creation);
                }
            }
        }

        public void checkRelease() {
            for (ClassOrInterfaceType named : source.nodesOf(ClassOrInterfaceType.class)) {
                Node parent = named.getParentNode().orElse(null);
                if (parent instanceof ObjectCreationExpr || parent instanceof ClassOrInterfaceType outer
                        && outer.getScope().orElse(null) == named) {
                    continue;
                }
                JdkType type = types.written(named);
                if (type != null && symbols.missing(type.raw())) {
                    releaseIssue(named.getName(), type.display());
                }
            }
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                JdkExpressions.Receiver receiver = types.receiver(reference.getScope(), 0);
                String name = reference.getIdentifier();
                if (receiver != null && !receiver.type().raw().isPrimitive()
                        && !JdkMembers.of(receiver.type().raw()).methods(name).isEmpty()
                        && !symbols.missing(receiver.type().raw())
                        && !symbols.available(receiver.type().raw(), name, false, List.of(), null, List.of())) {
                    releaseIssue(reference, receiver.type().display() + "::" + name);
                }
            }
        }

        public void releaseIssue(Node location, String member) {
            result.add(new Finding(Kind.RELEASE, source, location, "В API Java " + symbols.release()
                    + ", выбранном для компиляции этого модуля, недоступен " + member
                    + ". Используйте совместимый API или согласуйте версию JDK и параметры сборки."));
        }

        public void checkReturn(ReturnStmt exit) {
            for (Node owner = exit.getParentNode().orElse(null); owner != null; owner = owner.getParentNode().orElse(null)) {
                if (owner instanceof LambdaExpr) {
                    return;
                }
                if (owner instanceof MethodDeclaration method) {
                    if (exit.getExpression().isPresent()) {
                        assignment(exit.getExpression().get(), types.written(method.getType()), "Возврат из метода");
                    } else if (!method.getType().isVoidType()) {
                        result.add(new Finding(Kind.ASSIGNMENT, source, exit, "Оператор return не возвращает значение,"
                                + " хотя метод объявлен с возвращаемым типом."));
                    }
                    return;
                }
                if (owner instanceof BodyDeclaration<?>) {
                    return;
                }
            }
        }

        public void assignment(Expression input, JdkType expected, String operation) {
            if (expected == null) {
                return;
            }
            JdkType supplied = types.value(input);
            GenericResults.Conflict conflict = types.genericConflict(input, expected);
            if (conflict != null) {
                result.add(new Finding(Kind.ASSIGNMENT, source, conflict.site(), "Для результата " + expected.display()
                        + " требуется элемент типа " + conflict.expected().display() + ", передан "
                        + conflict.actual().display() + ". Проверьте аргументы обобщённого метода."));
                return;
            }
            if (supplied == null || JavaConversions.assignment(input, supplied, expected)) {
                return;
            }
            String message = operation + " требует тип " + expected.display() + ", выражение имеет тип "
                    + supplied.display() + ". Проверьте контракт и допустимый диапазон значения перед преобразованием.";
            result.add(new Finding(Kind.ASSIGNMENT, source, input, message));
        }

        public static String member(JdkExpressions.Site site) {
            String type = site.owner().display();
            return JdkMembers.CONSTRUCTOR.equals(site.name()) ? "new " + type : type + "." + site.name();
        }

        @Override
        public void observe(JdkExpressions.Site site, Selection selection) {
            if (!inspectCalls || selection == Selection.UNKNOWN) {
                return;
            }
            String name = site.name();
            Node location = site.location();
            Class<?> raw = site.owner().raw();
            if (selection.failure() == null) {
                if (symbols != null && !symbols.available(raw, name, site.typeAccess(), selection.possible(),
                        site.arguments(), site.values())) {
                    releaseIssue(location, member(site));
                }
                return;
            }
            if (symbols != null && selection.failure() == JdkInvocation.Failure.UNKNOWN_METHOD
                    && symbols.available(raw, name, site.typeAccess(), List.of(), site.arguments(), site.values())) {
                return;
            }
            String type = site.owner().display();
            String member = member(site);
            String detail = switch (selection.failure()) {
                case UNKNOWN_METHOD -> "В публичном API " + type + " нет метода " + name
                        + ". Проверьте имя и тип получателя.";
                case INSTANCE_REQUIRED -> "Для вызова " + member + " нужен экземпляр класса.";
                case ARGUMENTS -> "У " + member + " нет публичной перегрузки с таким набором аргументов."
                        + " Проверьте число, порядок и типы параметров.";
                case AMBIGUOUS -> "Для " + member + " подходят несколько перегрузок без самой узкой сигнатуры."
                        + " Уточните тип аргумента null.";
                case CONSTRUCTION -> "Тип " + type + " нельзя создать таким вызовом конструктора."
                        + " Проверьте видимость конструктора или фабричный метод.";
            };
            result.add(new Finding(Kind.INVOCATION, source, location, detail + " Проверен JDK " + Runtime.version().feature() + "."));
        }
    }
}
