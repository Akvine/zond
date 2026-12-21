package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Constraints;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodSignatures;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Доказательство явной проверки всех обязательных свойств до первого прочего использования DTO. */
public final class ManualDtoChecks {
    private static final int MAX_DEPTH = 5;
    private static final Set<String> PRECONDITIONS = Set.of("notNull", "requireNonNull", "checkNotNull");
    private static final Set<String> OWNERS = Set.of("Assert", "Asserts", "Objects", "Preconditions", "Validate");
    private final List<SourceFile> files;
    private final ProjectClasses classes;

    public ManualDtoChecks(List<SourceFile> files) {
        this.files = files;
        this.classes = ProjectClasses.of(files);
    }

    public boolean covers(List<Parameter> entries, ClassOrInterfaceDeclaration owner, String property,
                          ClassOrInterfaceDeclaration nested) {
        if (entries.isEmpty() || !DirectProperties.directGetter(owner, property, getterName(property))) {
            return false;
        }
        Set<String> getters = requiredGetters(nested);
        if (getters.isEmpty()) {
            return false;
        }
        for (Parameter entry : entries) {
            if (!(entry.getParentNode().orElse(null) instanceof MethodDeclaration declaration)
                    || !LocalTypes.typeName(entry.getType()).equals(owner.getNameAsString())) {
                return false;
            }
            int position = declaration.getParameters().indexOf(entry);
            List<MethodDeclaration> targets = implementations(declaration);
            if (targets.isEmpty() || targets.size() > 8 || targets.stream().anyMatch(method ->
                    !checks(method, position, getterName(property), getters, MAX_DEPTH))) {
                return false;
            }
        }
        return true;
    }

    private Set<String> requiredGetters(ClassOrInterfaceDeclaration type) {
        if (!type.getExtendedTypes().isEmpty() || Constraints.hasAny(type)
                || type.getMethods().stream().anyMatch(Constraints::hasAny)) {
            return Set.of();
        }
        Set<String> getters = new HashSet<>();
        for (FieldDeclaration field : type.getFields()) {
            if (field.isStatic() || !Constraints.hasAny(field)) {
                continue;
            }
            if (field.getAnnotations().stream().filter(Constraints::isConstraint)
                    .anyMatch(annotation -> !annotation.getName().getIdentifier().equals("NotNull"))
                    || field.getVariables().size() != 1 || Constraints.cascaded(field)) {
                return Set.of();
            }
            String name = field.getVariable(0).getNameAsString();
            if (!DirectProperties.directGetter(type, name, getterName(name))) {
                return Set.of();
            }
            getters.add(getterName(name));
        }
        return getters;
    }

    private String getterName(String property) {
        return "get" + Character.toUpperCase(property.charAt(0)) + property.substring(1);
    }

    private List<MethodDeclaration> implementations(MethodDeclaration declaration) {
        List<MethodDeclaration> targets = new ArrayList<>();
        if (declaration.getBody().isPresent()) {
            targets.add(declaration);
        }
        for (ClassOrInterfaceDeclaration type : classes.all()) {
            if (type.isInterface()) {
                continue;
            }
            for (MethodDeclaration candidate : type.getMethodsByName(declaration.getNameAsString())) {
                if (candidate.getBody().isPresent() && MethodSignatures.overrides(candidate, declaration)
                        && ProjectDeclarations.of(type).ancestors(type).stream()
                        .anyMatch(parent -> parent == declaration.getParentNode().orElse(null))) {
                    targets.add(candidate);
                }
            }
        }
        return targets;
    }

    private boolean checks(MethodDeclaration method, int index, String getter, Set<String> needed, int depth) {
        if (depth == 0 || method.getBody().isEmpty() || index < 0 || index >= method.getParameters().size()) {
            return false;
        }
        Set<String> remaining = new HashSet<>(needed);
        Parameter input = method.getParameter(index);
        for (Statement statement : method.getBody().get().getStatements()) {
            Statement next = unwrapGuard(statement, input, getter);
            if (next == null || !next.isExpressionStmt()
                    || !(next.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                    || call.getArguments().isEmpty()) {
                return false;
            }
            Expression argument = Nodes.unwrap(call.getArgument(0));
            if (isPrecondition(call)) {
                if (getter == null && argument instanceof MethodCallExpr read && reads(read, input)) {
                    remaining.remove(read.getNameAsString());
                    if (remaining.isEmpty()) {
                        return true;
                    }
                } else if (!sameInput(argument, input)) {
                    return false;
                }
                continue;
            }
            boolean child = getter != null && isGetter(argument, input, getter);
            if (!child && !sameInput(argument, input)) {
                return false;
            }
            List<MethodDeclaration> targets = CallGraph.of(files).targetsOf(call);
            return targets.size() == 1
                    && checks(targets.getFirst(), 0, child ? null : getter, remaining, depth - 1);
        }
        return false;
    }

    private boolean isPrecondition(MethodCallExpr call) {
        return PRECONDITIONS.contains(call.getNameAsString())
                && call.getScope().map(Object::toString).filter(OWNERS::contains).isPresent();
    }

    private Statement unwrapGuard(Statement statement, Parameter input, String getter) {
        if (getter == null || !(statement instanceof IfStmt branch)) {
            return statement;
        }
        Expression test = Nodes.unwrap(branch.getCondition());
        if (!NonNullChecks.provesNonNull(test, true, input.getNameAsString() + "." + getter + "()")) {
            return null;
        }
        Statement body = branch.getThenStmt();
        return body instanceof BlockStmt block && block.getStatements().size() == 1 ? block.getStatement(0) : body;
    }

    private boolean isGetter(Expression value, Parameter input, String name) {
        return value instanceof MethodCallExpr read && name.equals(read.getNameAsString()) && reads(read, input);
    }

    private boolean reads(MethodCallExpr read, Parameter input) {
        return read.getArguments().isEmpty() && read.getScope().filter(scope -> sameInput(scope, input)).isPresent();
    }

    private boolean sameInput(Expression value, Parameter input) {
        return value instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) == input;
    }
}
