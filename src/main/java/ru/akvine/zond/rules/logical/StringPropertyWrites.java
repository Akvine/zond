package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Наблюдаемые присваивания в проекте снижают уверенность, но не исключают внешние записи. */
public final class StringPropertyWrites {
    private static final Set<String> PRIMITIVES = Set.of("int", "long", "short", "byte", "boolean", "char", "float", "double");
    private final Map<VariableDeclarator, Boolean> cache = new java.util.IdentityHashMap<>();
    private final List<SourceFile> files;
    private final CallValueContracts contracts;
    private Map<String, List<MethodCallExpr>> setters;

    public StringPropertyWrites(List<SourceFile> files) {
        this.files = files;
        this.contracts = new CallValueContracts(files, "String", StringPropertyWrites::constant);
    }

    public static boolean constant(Expression expression) {
        return expression.isStringLiteralExpr() || expression.isTextBlockLiteralExpr()
                || expression instanceof MethodCallExpr call && call.getNameAsString().equals("valueOf")
                && call.getArguments().size() == 1 && MethodCalls.isStaticCallOn(call, "java.lang.String")
                && LocalTypes.typeOf(call.getArgument(0)).filter(PRIMITIVES::contains).isPresent();
    }

    public boolean supplied(NameExpr name) {
        return contracts.suppliedByCallers(name);
    }

    public boolean initialized(MethodCallExpr getter) {
        if (!getter.getNameAsString().startsWith("get") || getter.getNameAsString().length() < 4
                || getter.getScope().isEmpty()) {
            return false;
        }
        Expression scope = getter.getScope().get();
        ClassOrInterfaceDeclaration type = LocalTypes.typeOf(scope).flatMap(ProjectClasses.of(files)::find).orElse(null);
        if (type == null || !Annotations.has(type, "AllArgsConstructor") || !type.getConstructors().isEmpty()
                || Annotations.hasAny(type, Set.of("NoArgsConstructor", "Builder", "RequiredArgsConstructor"))) {
            return false;
        }
        String suffix = getter.getNameAsString().substring(3);
        String property = Character.toLowerCase(suffix.charAt(0)) + suffix.substring(1);
        FieldDeclaration field = type.getFieldByName(property).orElse(null);
        if (field == null || !field.isPrivate() || field.isStatic() || field.getVariables().size() != 1
                || !DirectProperties.directGetter(type, property, getter.getNameAsString())
                || !DirectProperties.simpleAccessors(type, property)) {
            return false;
        }
        VariableDeclarator member = field.getVariable(0);
        return cache.computeIfAbsent(member, key -> observed(type, member, "set" + suffix));
    }

    private boolean observed(ClassOrInterfaceDeclaration type, VariableDeclarator member, String setter) {
        List<VariableDeclarator> parameters = type.getFields().stream().filter(field -> !field.isStatic())
                .flatMap(field -> field.getVariables().stream()
                        .filter(variable -> !field.isFinal() || variable.getInitializer().isEmpty())).toList();
        int position = parameters.indexOf(member);
        if (position < 0 || !LocalTypes.typeName(member.getType()).equals("String")) {
            return false;
        }
        boolean constructed = false;
        for (SourceFile source : files) {
            for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
                if (creation.getType().getNameAsString().equals(type.getNameAsString())) {
                    if (creation.getArguments().size() != parameters.size() || !known(creation.getArgument(position))) {
                        return false;
                    }
                    constructed = true;
                }
            }
            if (source.nodesOf(MethodReferenceExpr.class).stream().anyMatch(ref ->
                    ref.getIdentifier().equals(setter) || ref.getIdentifier().equals("new")
                    && ref.getScope().toString().equals(type.getNameAsString()))) {
                return false;
            }
        }
        return constructed && calls(setter).stream()
                .allMatch(call -> call.getArguments().size() == 1 && known(call.getArgument(0)));
    }

    private List<MethodCallExpr> calls(String name) {
        if (setters == null) {
            setters = new HashMap<>();
            for (SourceFile source : files) {
                for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                    String method = call.getNameAsString();
                    if (method.startsWith("set")) {
                        setters.computeIfAbsent(method, key -> new java.util.ArrayList<>()).add(call);
                    }
                }
            }
        }
        return setters.getOrDefault(name, List.of());
    }

    private boolean known(Expression expression) {
        return contracts.nonNull(expression)
                || expression instanceof NameExpr name && BooleanFlow.nonNull(name, contracts::nonNull);
    }
}
