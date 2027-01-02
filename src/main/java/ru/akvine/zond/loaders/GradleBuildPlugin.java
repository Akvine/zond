package ru.akvine.zond.loaders;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.SwitchStmt;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Распознаёт прямую настройку compileClasspath внутри Java-плагина из buildSrc. */
public final class GradleBuildPlugin {
    private static final List<String> COMPILE = List.of(
            "compileClasspath", "testCompileClasspath", "testFixturesCompileClasspath");

    private GradleBuildPlugin() {
    }

    public static List<String> links(String name, String code) {
        if (!code.contains("extendsFrom")) {
            return List.of();
        }
        try {
            JavaParser parser = new JavaParser(new ParserConfiguration().setAttributeComments(false)
                    .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21).setStoreTokens(false));
            CompilationUnit unit = parser.parse(code).getResult().orElse(null);
            if (unit == null) {
                return List.of();
            }
            for (ClassOrInterfaceDeclaration type : unit.findAll(ClassOrInterfaceDeclaration.class)) {
                if (type.getFullyQualifiedName().filter(name::equals).isEmpty()
                        || type.getImplementedTypes().stream().noneMatch(parent -> parent.getNameAsString().equals("Plugin"))) {
                    continue;
                }
                for (MethodDeclaration apply : type.getMethodsByName("apply")) {
                    if (apply.getBody().isPresent() && apply.getParameters().size() == 1
                            && apply.getParameter(0).getType().toClassOrInterfaceType()
                            .filter(target -> target.getNameAsString().equals("Project")).isPresent()) {
                        return configurationLinks(type, apply);
                    }
                }
            }
        } catch (RuntimeException | StackOverflowError malformed) {
            return List.of();
        }
        return List.of();
    }

    private static List<String> configurationLinks(ClassOrInterfaceDeclaration type, MethodDeclaration apply) {
        String project = apply.getParameter(0).getNameAsString();
        Map<String, String> constants = new HashMap<>();
        type.getFields().stream().filter(field -> field.isStatic() && field.isFinal())
                .flatMap(field -> field.getVariables().stream()).forEach(variable -> variable.getInitializer()
                        .filter(Expression::isStringLiteralExpr).ifPresent(value ->
                                constants.put(variable.getNameAsString(), value.asStringLiteralExpr().asString())));
        Map<String, String> names = new HashMap<>();
        for (VariableDeclarator variable : apply.findAll(VariableDeclarator.class)) {
            if (variable.getInitializer().orElse(null) instanceof MethodCallExpr call
                    && (call.getNameAsString().equals("create") || call.getNameAsString().equals("getByName"))
                    && configuration(call, project) && !conditional(call, apply)) {
                String name = literal(call.getArgument(0), constants);
                if (name != null && name.matches("\\w+")) {
                    names.put(variable.getNameAsString(), name);
                }
            }
        }
        Set<String> links = new LinkedHashSet<>();
        for (MethodCallExpr call : apply.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("extendsFrom") || conditional(call, apply)
                    || !(call.getScope().orElse(null) instanceof MethodCallExpr bucket)
                    || !bucket.getNameAsString().equals("getByName") || !configuration(bucket, project)) {
                continue;
            }
            Expression key = bucket.getArgument(0);
            String fixed = literal(key, constants);
            for (Expression argument : call.getArguments()) {
                String parent = argument.isNameExpr() ? names.get(argument.asNameExpr().getNameAsString()) : null;
                if (parent == null) {
                    continue;
                }
                if (fixed != null && COMPILE.contains(fixed)) {
                    links.add(fixed + ".extendsFrom(" + parent + ")");
                } else if (everySourceSet(key)) {
                    COMPILE.forEach(scope -> links.add(scope + ".extendsFrom(" + parent + ")"));
                }
            }
        }
        return List.copyOf(links);
    }

    private static boolean configuration(MethodCallExpr bucket, String project) {
        return bucket.getArguments().size() == 1 && bucket.getScope().orElse(null) instanceof MethodCallExpr receiver
                && receiver.getNameAsString().equals("getConfigurations") && receiver.getArguments().isEmpty()
                && receiver.getScope().filter(Expression::isNameExpr)
                .filter(name -> name.asNameExpr().getNameAsString().equals(project)).isPresent();
    }

    private static String literal(Expression expression, Map<String, String> constants) {
        if (expression.isStringLiteralExpr()) {
            return expression.asStringLiteralExpr().asString();
        }
        return expression.isNameExpr() ? constants.get(expression.asNameExpr().getNameAsString()) : null;
    }

    private static boolean everySourceSet(Expression expression) {
        if (!(expression instanceof MethodCallExpr name) || !name.getNameAsString().equals("getCompileClasspathConfigurationName")
                || !name.getArguments().isEmpty() || name.getScope().filter(Expression::isNameExpr).isEmpty()) {
            return false;
        }
        LambdaExpr lambda = name.findAncestor(LambdaExpr.class).orElse(null);
        return lambda != null && lambda.getParameters().size() == 1
                && lambda.getParameter(0).getNameAsString().equals(name.getScope().orElseThrow().asNameExpr().getNameAsString())
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr action
                && Set.of("all", "configureEach").contains(action.getNameAsString());
    }

    private static boolean conditional(Node site, MethodDeclaration apply) {
        for (Node owner = site; owner != null && owner != apply; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof IfStmt || owner instanceof SwitchStmt || owner instanceof MethodDeclaration) {
                return true;
            }
        }
        return false;
    }
}
