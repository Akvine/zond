package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.UrlOrigins.Protocol;

import java.util.Set;

/** Привязывает адрес к источнику ресурса. Один и тот же Resource может читать classpath, файл или удалённый URL. */
public final class ResourceOrigins {
    private static final String IO = "org.springframework.core.io.";
    private static final Set<String> LOCAL = Set.of("ClassPathResource", "FileSystemResource", "PathResource",
            "FileUrlResource", "ByteArrayResource");
    private static final Set<String> READS = Set.of("exists", "lastModified", "getInputStream", "contentLength",
            "getContentAsByteArray", "getContentAsString", "isReadable", "readableChannel", "getURL");
    private static final Set<String> ENUMERATION = Set.of("nextElement", "asIterator", "iterator", "next", "stream");
    private static final Set<String> LOADERS = Set.of("ResourceLoader", "DefaultResourceLoader", "ResourcePatternResolver",
            "PathMatchingResourcePatternResolver", "ApplicationContext");
    private static final Set<String> CLASS_LOADS = Set.of("getResources", "getSystemResources", "findResources", "resources");

    private ResourceOrigins() {
    }

    public static boolean type(Node use, String name, String namespace) {
        String qualified = namespace + name;
        return LibraryTypes.imported(use, qualified, name)
                || ProjectDeclarations.of(use).find(name, use)
                .flatMap(declaration -> declaration.getFullyQualifiedName()).filter(qualified::equals).isPresent();
    }

    public static Protocol creation(ObjectCreationExpr resource, Node entry, CallChains.Step step, int remaining) {
        String name = resource.getType().getNameAsString();
        if (LOCAL.contains(name) && (LibraryTypes.isType(resource.getType(), IO + name) || type(resource, name, IO))) {
            return Protocol.LOCAL;
        }
        if (name.equals("UrlResource") && !resource.getArguments().isEmpty()
                && (LibraryTypes.isType(resource.getType(), IO + name) || type(resource, name, IO))) {
            return UrlOrigins.resolve(resource.getArgument(0), entry, step, remaining);
        }
        return Protocol.UNKNOWN;
    }

    public static Protocol enclosingResource(Node entry, CallChains.Step step, int remaining) {
        if (step == null || remaining <= 0) {
            return Protocol.UNKNOWN;
        }
        Node site = step.incoming() == null ? entry : step.incoming();
        if (!(site instanceof MethodCallExpr call)) {
            return Protocol.UNKNOWN;
        }
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null || receiver.isThisExpr() || receiver.isSuperExpr()) {
            return enclosingResource(entry, step.previous(), remaining - 1);
        }
        return UrlOrigins.resolve(receiver, entry, step.previous(), remaining - 1);
    }

    public static Protocol variable(VariableDeclarator declaration, Node entry, CallChains.Step step, int remaining) {
        if (declaration.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt loop
                && !ConstantValues.isReassigned(declaration)) {
            return UrlOrigins.resolve(loop.getIterable(), entry, step, remaining);
        }
        return Protocol.UNKNOWN;
    }

    public static boolean classpathConstant(Expression expression) {
        if (!expression.isFieldAccessExpr()) {
            return false;
        }
        Expression scope = expression.asFieldAccessExpr().getScope();
        String name = MethodCalls.receiverName(scope);
        return switch (expression.asFieldAccessExpr().getNameAsString()) {
            case "CLASSPATH_URL_PREFIX" -> name.equals("ResourceLoader") && type(scope, name, IO)
                    || name.equals("ResourceUtils") && type(scope, name, "org.springframework.util.");
            case "CLASSPATH_ALL_URL_PREFIX" -> name.equals("ResourcePatternResolver") && type(scope, name, IO + "support.");
            default -> false;
        };
    }

    /** Повторный вызов через декоратор Resource сохраняет адрес внешнего ресурса. */
    public static Protocol path(Node entry, CallChains.Step step) {
        for (CallChains.Step current = step; current != null; current = current.previous()) {
            Node site = current.incoming() == null ? entry : current.incoming();
            if (!(site instanceof MethodCallExpr call)) {
                continue;
            }
            String name = call.getNameAsString();
            Expression address;
            if (name.equals("getResources") && call.getArguments().size() == 1 && standard(current)) {
                address = call.getArgument(0);
            } else if (READS.contains(name) && call.getScope().isPresent()) {
                address = call.getScope().orElseThrow();
            } else {
                continue;
            }
            Protocol protocol = UrlOrigins.resolve(address, entry, current.previous(), 20);
            if (protocol != Protocol.UNKNOWN) {
                return protocol;
            }
        }
        return Protocol.UNKNOWN;
    }

    public static boolean standard(CallChains.Step step) {
        return step != null && step.method().findCompilationUnit().flatMap(unit -> unit.getPackageDeclaration())
                .map(pkg -> pkg.getNameAsString() + ".").filter(pkg -> pkg.startsWith(IO)).isPresent();
    }

    public static Protocol call(MethodCallExpr method, Expression receiver, Node entry, CallChains.Step step, int remaining) {
        String name = method.getNameAsString();
        if (CLASS_LOADS.contains(name)) {
            if (LibrarySymbols.on(method, "java.lang.ClassLoader") || LibraryTypes.matches(receiver, Set.of("ClassLoader"))
                    || receiver instanceof MethodCallExpr source && source.getNameAsString().equals("getClassLoader")
                    && source.getScope().filter(Expression::isClassExpr).isPresent()) {
                return Protocol.LOCAL;
            }
        }
        if (ENUMERATION.contains(name) && method.getArguments().isEmpty()) {
            return UrlOrigins.resolve(receiver, entry, step, remaining);
        }
        if (name.equals("list") && method.getArguments().size() == 1
                && LibrarySymbols.on(method, "java.util.Collections")) {
            return UrlOrigins.resolve(method.getArgument(0), entry, step, remaining);
        }
        if (name.equals("getURL") && method.getArguments().isEmpty()) {
            return receiver.isThisExpr() ? enclosingResource(entry, step, remaining)
                    : UrlOrigins.resolve(receiver, entry, step, remaining);
        }
        if ((name.equals("getResource") || name.equals("getResources")) && method.getArguments().size() == 1) {
            String type = LocalTypes.typeOf(receiver).orElse("");
            if (LOADERS.contains(type)) {
                String namespace = switch (type) {
                    case "ResourcePatternResolver", "PathMatchingResourcePatternResolver" -> IO + "support.";
                    case "ApplicationContext" -> "org.springframework.context.";
                    default -> IO;
                };
                if (type(receiver, type, namespace) || LibraryTypes.isType(receiver, namespace + type)) {
                    return UrlOrigins.resolve(method.getArgument(0), entry, step, remaining);
                }
            }
        }
        return Protocol.UNKNOWN;
    }
}
