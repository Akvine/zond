package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Выбор перегрузки и привязка IN к параметрам запроса по позиции или имени. */
public final class RepositoryCallContracts {
    private static final Pattern IN = Pattern.compile("(?i)\\bin\\s*\\(?\\s*(?::([\\p{L}_$][\\p{L}\\p{N}_$]*)|\\?(\\d+))");
    private static final Set<String> COLLECTIONS = Set.of("List", "Set", "Collection", "Iterable", "ArrayList", "HashSet");
    private final ProjectClasses classes;

    public RepositoryCallContracts(ProjectClasses classes) {
        this.classes = classes;
    }

    public boolean defaultDelete(MethodCallExpr call) {
        ClassOrInterfaceDeclaration repository = owner(call).orElse(null);
        if (repository != null && (!Queries.isSpringDataRepository(repository, classes)
                || Repositories.storeOf(List.of(repository)) != Repositories.Store.TRANSACTIONAL)) {
            return false;
        }
        Optional<MethodDeclaration> selected = select(call, repository);
        if (selected.isEmpty()) {
            return true;
        }
        MethodDeclaration method = selected.get();
        return method.getBody().isEmpty() && Queries.find(method).isEmpty()
                && !Annotations.has(method, "Modifying")
                && (method.getParameters().isEmpty() || "Iterable".equals(LocalTypes.typeName(method.getParameter(0).getType())));
    }

    public List<Expression> inArguments(MethodCallExpr call, boolean derived) {
        ClassOrInterfaceDeclaration owner = owner(call).orElse(null);
        MethodDeclaration method = select(call, owner).orElse(null);
        if (method == null) {
            return derived ? call.getArguments() : List.of();
        }
        Optional<AnnotationExpr> query = Queries.find(method);
        if (query.isPresent()) {
            return Queries.text(query.get()).map(sql -> boundArguments(call, method, sql)).orElse(List.of());
        }
        if (!derived) {
            return List.of();
        }
        List<Expression> result = new ArrayList<>();
        for (int i = 0; i < method.getParameters().size() && i < call.getArguments().size(); i++) {
            Parameter parameter = method.getParameter(i);
            if (COLLECTIONS.contains(LocalTypes.typeName(parameter.getType())) || parameter.getType().isArrayType()) {
                result.add(call.getArgument(i));
            }
        }
        return result;
    }

    private List<Expression> boundArguments(MethodCallExpr call, MethodDeclaration method, String query) {
        Set<String> keys = new HashSet<>();
        Matcher matcher = IN.matcher(SqlLexer.mask(query));
        while (matcher.find()) {
            keys.add(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
        }
        if (keys.isEmpty()) {
            return List.of();
        }
        List<Expression> bound = new ArrayList<>();
        for (int i = 0; i < method.getParameters().size() && i < call.getArguments().size(); i++) {
            Parameter parameter = method.getParameter(i);
            if (keys.contains(Integer.toString(i + 1)) || keys.contains(bindingName(parameter))) {
                bound.add(call.getArgument(i));
            }
        }
        return bound;
    }

    private String bindingName(Parameter parameter) {
        return Annotations.find(parameter, "Param").flatMap(annotation -> annotation.isSingleMemberAnnotationExpr()
                        ? Optional.of(annotation.asSingleMemberAnnotationExpr().getMemberValue())
                        : Queries.member(annotation, "value"))
                .filter(Expression::isStringLiteralExpr).map(value -> value.asStringLiteralExpr().asString())
                .orElseGet(parameter::getNameAsString);
    }

    private Optional<MethodDeclaration> select(MethodCallExpr call, ClassOrInterfaceDeclaration owner) {
        Optional<MethodDeclaration> resolved = Types.declaration(call);
        if (resolved.isPresent() || owner == null) {
            return resolved;
        }
        return MethodCalls.findCallee(call, owner);
    }

    private Optional<ClassOrInterfaceDeclaration> owner(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null) {
            return Optional.empty();
        }
        if (LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator variable
                && variable.getType().isClassOrInterfaceType()) {
            return classes.resolve(variable.getType().asClassOrInterfaceType());
        }
        return LocalTypes.typeOf(receiver).flatMap(classes::find);
    }
}
