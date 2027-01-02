package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;

import java.util.Locale;
import java.util.Set;

/** Транспорт URL зависит от схемы исходного адреса. Преобразование URI.toURL сохраняет её. */
public final class UrlOrigins {
    private static final int MAX_STEPS = 32;
    private static final Set<String> RESOURCE = Set.of("getResource", "findResource", "getSystemResource", "getLocation");

    public enum Protocol {
        LOCAL, NETWORK, UNKNOWN
    }

    private UrlOrigins() {
    }

    public static boolean opensUrl(MethodCallExpr operation) {
        return operation.getScope().isPresent() && switch (operation.getNameAsString()) {
            case "openStream" -> operation.getArguments().isEmpty();
            case "openConnection" -> operation.getArguments().size() <= 1;
            default -> false;
        };
    }

    public static Protocol protocol(Expression value) {
        return resolve(value, null, null, MAX_STEPS);
    }

    public static boolean reachable(Node entry, CallChains.Step step, Node operation) {
        if (!(operation instanceof MethodCallExpr call) || !opensUrl(call)) {
            return true;
        }
        return source(entry, step, call) != Protocol.LOCAL;
    }

    public static Protocol source(Node entry, CallChains.Step step, MethodCallExpr call) {
        Protocol direct = resolve(call.getScope().orElseThrow(), entry, step, MAX_STEPS);
        if (direct == Protocol.UNKNOWN && ResourceOrigins.standard(step)) {
            return ResourceOrigins.path(entry, step);
        }
        return direct;
    }

    public static boolean uncertainResource(Node entry, CallChains.Step step, Node operation) {
        return operation instanceof MethodCallExpr call && opensUrl(call) && ResourceOrigins.standard(step)
                && source(entry, step, call) == Protocol.UNKNOWN;
    }

    public static Protocol resolve(Expression input, Node entry, CallChains.Step step, int remaining) {
        if (remaining <= 0) {
            return Protocol.UNKNOWN;
        }
        Expression value = Nodes.unwrap(input);
        int next = remaining - 1;
        if (value instanceof StringLiteralExpr literal) {
            return scheme(literal.asString());
        }
        if (value instanceof CastExpr cast) {
            return resolve(cast.getExpression(), entry, step, next);
        }
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            return resolve(binary.getLeft(), entry, step, next);
        }
        if (value instanceof ConditionalExpr choice) {
            Boolean condition = ConstantValues.condition(choice.getCondition()).orElse(null);
            if (condition != null) {
                return resolve(condition ? choice.getThenExpr() : choice.getElseExpr(), entry, step, next);
            }
            Protocol left = resolve(choice.getThenExpr(), entry, step, next / 2);
            return left != Protocol.UNKNOWN && left == resolve(choice.getElseExpr(), entry, step, next / 2)
                    ? left : Protocol.UNKNOWN;
        }
        if (value instanceof ObjectCreationExpr object) {
            String name = object.getType().getNameAsString();
            if ((name.equals("URI") || name.equals("URL")) && !object.getArguments().isEmpty()
                    && LibraryTypes.compatible(object.getType(), "java.net." + name)) {
                if (object.getArguments().size() == 1) {
                    return resolve(object.getArgument(0), entry, step, next);
                }
                if (name.equals("URL") && object.getArguments().size() == 2) {
                    return resolve(object.getArgument(1), entry, step, next);
                }
                if (object.getArgument(0) instanceof StringLiteralExpr literal) {
                    return scheme(literal.asString() + ":");
                }
            }
            return ResourceOrigins.creation(object, entry, step, next);
        }
        if (value instanceof MethodCallExpr call) {
            String name = call.getNameAsString();
            if (name.equals("create") && call.getArguments().size() == 1 && LibrarySymbols.on(call, "java.net.URI")
                    || name.equals("of") && call.getArguments().size() == 2 && call.getArgument(1).isNullLiteralExpr()
                    && LibrarySymbols.on(call, "java.net.URL")) {
                return resolve(call.getArgument(0), entry, step, next);
            }
            if (call.getScope().isEmpty()) {
                return name.equals("getURL") && call.getArguments().isEmpty()
                        ? ResourceOrigins.enclosingResource(entry, step, next) : Protocol.UNKNOWN;
            }
            Expression receiver = call.getScope().orElseThrow();
            if (name.equals("formatted") || call.getArguments().isEmpty()
                    && (name.equals("toURL") || name.equals("normalize") || name.equals("toAbsolutePath"))) {
                return resolve(receiver, entry, step, next);
            }
            if (name.equals("toUri") || name.equals("toURI")) {
                if (DefaultPath.local(receiver)) {
                    return Protocol.LOCAL;
                }
                return resolve(receiver, entry, step, next);
            }
            if (RESOURCE.contains(name) && (receiver.isClassExpr()
                    || receiver instanceof MethodCallExpr source && source.getNameAsString().equals("getClass")
                    || LibraryTypes.matches(receiver, Set.of("ClassLoader", "Class", "CodeSource")))) {
                return Protocol.LOCAL;
            }
            return ResourceOrigins.call(call, receiver, entry, step, next);
        }
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            if (ResourceOrigins.classpathConstant(value)) {
                return Protocol.LOCAL;
            }
            Node binding = LocalTypes.findDeclaration(value).orElse(null);
            if (binding instanceof VariableDeclarator variable && variable.getInitializer().isPresent()
                    && (variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                    ? field.isFinal() : !ConstantValues.isReassigned(variable))) {
                return resolve(variable.getInitializer().orElseThrow(), entry, step, next);
            }
            if (binding instanceof VariableDeclarator variable) {
                if (step != null && variable.getParentNode().orElse(null) instanceof FieldDeclaration
                        && step.method().findAncestor(com.github.javaparser.ast.body.TypeDeclaration.class)
                        .map(type -> type.getNameAsString().equals("UrlResource")).orElse(false)
                        && ResourceOrigins.type(step.method(), "UrlResource", "org.springframework.core.io.")) {
                    return ResourceOrigins.enclosingResource(entry, step, next);
                }
                return ResourceOrigins.variable(variable, entry, step, next);
            }
            if (step != null && binding instanceof Parameter parameter
                    && parameter.getParentNode().orElse(null) == step.method()
                    && !parameter.isVarArgs() && !ConstantValues.isReassigned(parameter)
                    && (step.incoming() == null ? entry : step.incoming()) instanceof MethodCallExpr call) {
                int position = step.method().getParameters().indexOf(parameter);
                if (position >= 0 && position < call.getArguments().size()) {
                    return resolve(call.getArgument(position), entry, step.previous(), next);
                }
            }
        }
        return Protocol.UNKNOWN;
    }

    public static boolean stringPath(Expression source) {
        Expression value = Nodes.unwrap(source);
        if (value.isStringLiteralExpr() || value instanceof BinaryExpr sum
                && sum.getOperator() == BinaryExpr.Operator.PLUS) {
            return true;
        }
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("toString")) {
            return true;
        }
        return LocalTypes.typeOf(value).map("String"::equals).orElse(false);
    }

    public static Protocol scheme(String prefix) {
        String address = prefix.stripLeading().toLowerCase(Locale.ROOT);
        if (address.startsWith("jar:")) {
            address = address.substring(4);
        }
        int end = address.indexOf(':');
        if (end < 0) {
            return Protocol.UNKNOWN;
        }
        return switch (address.substring(0, end)) {
            case "http", "https", "ftp", "ftps" -> Protocol.NETWORK;
            case "file", "jrt", "classpath", "classpath*" -> Protocol.LOCAL;
            default -> Protocol.UNKNOWN;
        };
    }
}
