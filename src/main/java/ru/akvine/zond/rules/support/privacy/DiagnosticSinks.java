package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ExceptionHierarchy;
import ru.akvine.zond.rules.support.FormattedValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.LogBindings.Field;
import ru.akvine.zond.rules.support.MessageArguments;
import ru.akvine.zond.rules.support.MethodCalls;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class DiagnosticSinks {
    public enum Sink {
        LOGGER("В лог"),
        CONSOLE("В консоль"),
        CONTEXT("В диагностический контекст"),
        EXCEPTION("В сообщение исключения");

        private final String location;

        private Sink(String location) {
            this.location = location;
        }

        public String location() {
            return location;
        }
    }

    public record Output(Sink sink, List<Field> fields) {
        public static Output of(Sink sink, Expression value) {
            return new Output(sink, List.of(new Field("", value)));
        }
    }

    private static final Set<String> PRINT = Set.of("print", "println", "printf", "format", "append");
    private static final Set<String> CONTEXT = Set.of("put", "putCloseable", "putAll", "push");
    private static final Set<String> ASSERTIONS = Set.of("notNull", "isTrue", "state", "hasLength",
            "hasText", "isNull", "notEmpty", "doesNotContain", "noNullElements");
    private static final Set<String> JUL = Set.of("fine", "finer", "finest", "config", "info", "warning", "severe");

    private DiagnosticSinks() {
    }

    public static Optional<Output> of(MethodCallExpr call) {
        return of(call, MessageArguments.LOCAL);
    }

    public static Optional<Output> of(MethodCallExpr call, MessageArguments context) {
        Optional<LogBindings> bindings = LogBindings.of(call, context);
        if (bindings.isPresent()) {
            LogBindings log = bindings.get();
            String pattern = context.template(log.message()).orElse(null);
            return Optional.of(new Output(Sink.LOGGER, log.rendered(pattern)));
        }
        List<Expression> args = call.getArguments();
        if (args.isEmpty()) {
            return Optional.empty();
        }
        String method = call.getNameAsString();
        if (PRINT.contains(method) && call.getScope().filter(DiagnosticSinks::console).isPresent()) {
            if (method.equals("format") || method.equals("printf")) {
                return Optional.of(new Output(Sink.CONSOLE, FormattedValues.format(args, context)));
            }
            return Optional.of(Output.of(Sink.CONSOLE, args.getFirst()));
        }
        if (CONTEXT.contains(method) && (MethodCalls.isStaticCallOn(call, "org.slf4j.MDC")
                || MethodCalls.isStaticCallOn(call, "org.apache.logging.log4j.ThreadContext"))) {
            if (args.size() == 2) {
                String label = context.template(args.getFirst()).orElse("");
                return Optional.of(new Output(Sink.CONTEXT, List.of(
                        new Field("", args.getFirst()), new Field(label, args.getLast()))));
            }
            return Optional.of(Output.of(Sink.CONTEXT, args.getFirst()));
        }
        if (args.size() == 2 && (method.equals("requireNonNull") && MethodCalls.isStaticCallOn(call, "java.util.Objects")
                || ASSERTIONS.contains(method) && MethodCalls.isStaticCallOn(call, "org.springframework.util.Assert"))) {
            return Optional.of(Output.of(Sink.EXCEPTION, args.getLast()));
        }
        if (JUL.contains(method) && call.getScope().filter(DiagnosticSinks::jul).isPresent()) {
            return Optional.of(Output.of(Sink.LOGGER, args.getFirst()));
        }
        if (method.equals("log") && args.size() >= 2 && call.getScope().filter(DiagnosticSinks::jul).isPresent()) {
            return Optional.of(new Output(Sink.LOGGER, julArguments(args, context)));
        }
        return Optional.empty();
    }

    public static boolean jul(Expression receiver) {
        return LibraryTypes.isType(receiver, "java.util.logging.Logger");
    }

    public static List<Field> julArguments(List<Expression> args, MessageArguments context) {
        Expression pattern = args.get(1);
        if (LogBindings.throwable(LocalTypes.typeOf(pattern).orElse("")) && args.size() == 3) {
            return List.of(new Field("", args.getLast()));
        }
        List<Field> values = new ArrayList<>();
        values.add(new Field("", pattern));
        List<Expression> parameters = new ArrayList<>();
        boolean unknownArray = context.collect(args, 2, parameters);
        String template = context.template(pattern).orElse(null);
        for (int i = 0; i < parameters.size(); i++) {
            if (template == null || template.contains("{" + i + "}") || template.contains("{" + i + ",")
                    || unknownArray && template.contains("{")) {
                values.add(new Field("", parameters.get(i)));
            }
        }
        return values;
    }

    public static boolean console(Expression scope) {
        if (!(scope instanceof FieldAccessExpr field)
                || !field.getNameAsString().equals("out") && !field.getNameAsString().equals("err")) {
            return false;
        }
        Expression owner = field.getScope();
        if (owner.isFieldAccessExpr()) {
            return owner.toString().equals("java.lang.System");
        }
        return owner.isNameExpr() && owner.asNameExpr().getNameAsString().equals("System")
                && LocalTypes.findDeclaration(owner).isEmpty()
                && LibraryTypes.imported(owner, "java.lang.System", "System");
    }

    public static boolean standardMessage(ObjectCreationExpr creation) {
        String name = creation.getType().getNameAsString();
        return !creation.getArguments().isEmpty() && LogBindings.throwable(name)
                && ProjectDeclarations.of(creation).find(name, creation).isEmpty()
                && !LogBindings.throwable(LocalTypes.typeOf(creation.getArgument(0)).orElse(""));
    }

    public static PrivateValue exception(ObjectCreationExpr creation, DiagnosticFlow flow) {
        String type = creation.getType().getNameAsString();
        List<Expression> args = creation.getArguments();
        if (args.isEmpty()) {
            return PrivateValue.UNKNOWN;
        }
        Optional<TypeDeclaration<?>> declaration = ProjectDeclarations.of(creation).find(type, creation);
        if (!LogBindings.throwable(type) && (declaration.isEmpty()
                || ExceptionHierarchy.of(creation, type).stream().noneMatch(LogBindings::throwable))) {
            return PrivateValue.UNKNOWN;
        }
        if (declaration.isPresent()) {
            List<ConstructorDeclaration> constructors = declaration.get().getConstructors().stream()
                    .filter(candidate -> candidate.getParameters().size() == args.size()).toList();
            if (constructors.size() != 1) {
                return PrivateValue.UNKNOWN;
            }
            ConstructorDeclaration selected = constructors.getFirst();
            if (selected.getBody().getStatements().isEmpty()
                    || !(selected.getBody().getStatement(0) instanceof ExplicitConstructorInvocationStmt parent)
                    || parent.isThis() || parent.getArguments().isEmpty()) {
                return PrivateValue.UNKNOWN;
            }
            return flow.constructed(selected, args, parent.getArgument(0));
        }
        if (LogBindings.throwable(LocalTypes.typeOf(args.getFirst()).orElse(""))) {
            return PrivateValue.UNKNOWN;
        }
        return flow.analyze(List.of(new Field("", args.getFirst())));
    }
}
