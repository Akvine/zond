package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.TypeParameter;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;
import java.util.Optional;

@UtilityClass
public class MethodCalls {
    public boolean overridesObjectEquals(MethodDeclaration method) {
        return method.getNameAsString().equals("equals") && !method.isStatic()
                && method.getType().asString().equals("boolean") && method.getParameters().size() == 1
                && !method.getParameter(0).isVarArgs()
                && LocalTypes.typeName(method.getParameter(0).getType()).equals("Object");
    }

    /** Проверяет полное имя, явный импорт и затенение библиотечного класса. */
    public boolean isStaticCallOn(MethodCallExpr call, String qualifiedName) {
        String simpleName = qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1);
        Expression scope = call.getScope().orElse(null);
        if (scope == null || !isType(scope, simpleName) || Types.isDeclaredInProject(call)) {
            return false;
        }
        if (scope.isFieldAccessExpr()) {
            return qualifiedName.equals(scope.toString());
        }
        if (LocalTypes.findDeclaration(scope).isPresent()) {
            return false;
        }
        CompilationUnit unit = call.findCompilationUnit().orElse(null);
        if (unit == null || ProjectDeclarations.of(unit).declaresIn(unit, simpleName)) {
            return false;
        }
        for (ImportDeclaration item : unit.getImports()) {
            if (!item.isAsterisk() && item.getName().getIdentifier().equals(simpleName)
                    && !item.getNameAsString().equals(qualifiedName)) {
                return false;
            }
        }
        return true;
    }

    public boolean isObjectsEquality(MethodCallExpr call) {
        return call.getArguments().size() == 2
                && (call.getNameAsString().equals("equals") && isStaticCallOn(call, "java.util.Objects")
                || call.getNameAsString().equals("equal") && isStaticCallOn(call, "com.google.common.base.Objects"));
    }


    /**
     * @return true для вызова вида Type.method(...), в том числе с полным именем типа: java.time.Type.method(...)
     */
    public boolean isCallOn(MethodCallExpr call, String typeName, String methodName) {
        return call.getNameAsString().equals(methodName)
                && call.getScope().filter(scope -> isType(scope, typeName)).isPresent()
                // Собственный класс проекта с тем же именем (свой Files, свой Objects) - это не библиотечный тип
                && !Types.isDeclaredInProject(call);
    }

    /**
     * @return последнее имя в выражении, на котором вызван метод:
     * this.userRepository -> userRepository, getClient() -> getClient, Files -> Files
     */
    public String receiverName(Expression scope) {
        Expression value = Nodes.unwrap(scope);
        if (value.isNameExpr() && value.getComment().isEmpty() && value.getOrphanComments().isEmpty()
                && value.asNameExpr().getName().getComment().isEmpty()
                && value.getParentNode().map(parent -> parent.getOrphanComments().isEmpty()).orElse(true)) {
            return value.asNameExpr().getNameAsString();
        }
        if (value.isFieldAccessExpr()) {
            return value.asFieldAccessExpr().getNameAsString();
        }
        if (value.isMethodCallExpr()) {
            return value.asMethodCallExpr().getNameAsString();
        }
        if (value.isTypeExpr()) {
            return LocalTypes.typeName(value.asTypeExpr().getType());
        }
        return value.toString();
    }

    public Optional<MethodDeclaration> findCallee(MethodCallExpr call, TypeDeclaration<?> owner) {
        return findCallee(call, DeclaredMembers.of(owner).methods(call.getNameAsString()));
    }

    /**
     * @param candidates методы класса, среди которых ищется вызванный
     * @return метод, на который приходится вызов. Перегрузки различаются по разрешенному вызову,
     * а без решателя - по числу и известным типам аргументов
     */
    public Optional<MethodDeclaration> findCallee(MethodCallExpr call, List<MethodDeclaration> candidates) {
        List<MethodDeclaration> sameShape = candidates.stream()
                .filter(method -> matches(method, call))
                .toList();
        if (sameShape.isEmpty()) {
            return Optional.empty();
        }

        Optional<MethodDeclaration> resolved = Types.declaration(call);
        if (resolved.isPresent()) {
            Optional<String> target = location(resolved.get());
            return sameShape.stream().filter(method -> method == resolved.get()
                    || target.isPresent() && target.equals(location(method))).findFirst();
        }
        if (Types.isLibraryCall(call)) {
            return Optional.empty();
        }

        // В candidates могут быть только аннотированные методы. Сначала выбираем из ВСЕХ перегрузок класса.
        if (sameShape.getFirst().getParentNode().orElse(null) instanceof TypeDeclaration<?> owner) {
            List<MethodDeclaration> overloads = DeclaredMembers.of(owner).methods(call.getNameAsString());
            if (overloads == candidates) {
                return selectOverload(call, sameShape);
            }
            List<MethodDeclaration> matching = overloads.stream().filter(method -> matches(method, call)).toList();
            return selectOverload(call, matching)
                    .filter(selected -> sameShape.stream().anyMatch(method -> method == selected));
        }
        return selectOverload(call, sameShape);
    }

    public boolean matches(MethodDeclaration method, MethodCallExpr call) {
        int size = method.getParameters().size();
        int count = call.getArguments().size();
        return method.getNameAsString().equals(call.getNameAsString())
                && (size == count || size > 0 && method.getParameter(size - 1).isVarArgs() && count >= size - 1)
                && LambdaArguments.compatible(method, call);
    }

    // В отсутствие решателя не угадываем между приведениями типов, автобоксингом и неизвестными аргументами.
    public static Optional<MethodDeclaration> selectOverload(MethodCallExpr call, List<MethodDeclaration> candidates) {
        if (candidates.size() <= 1) {
            return candidates.stream().findFirst();
        }
        Optional<MethodDeclaration> standard = StandardOverloads.select(call, candidates);
        if (standard.isPresent()) {
            return standard;
        }
        List<String> types = call.getArguments().stream().map(arg -> LocalTypes.typeOf(arg).orElse("")).toList();
        List<MethodDeclaration> exact = candidates.stream().filter(method -> exactParameters(method, types)).toList();
        if (!exact.isEmpty() || call.getTypeArguments().isPresent()) {
            return exact.size() == 1 ? Optional.of(exact.getFirst()) : Optional.empty();
        }
        List<MethodDeclaration> bounded = candidates.stream()
                .filter(method -> !method.getTypeParameters().isEmpty() && matchesBounds(method, types)).toList();
        return bounded.size() == 1 ? Optional.of(bounded.getFirst()) : Optional.empty();
    }

    /** Подставляем только точное совпадение с границей T. Более узкий аргумент может выбрать другую перегрузку. */
    public boolean matchesBounds(MethodDeclaration method, List<String> types) {
        if (method.getParameters().size() != types.size()) {
            return false;
        }
        for (int i = 0; i < types.size(); i++) {
            Parameter parameter = method.getParameter(i);
            String name = LocalTypes.typeName(parameter.getType().getElementType());
            String bound = typeBound(method, name);
            int dimensions = parameter.getType().getArrayLevel() + (parameter.isVarArgs() ? 1 : 0);
            if (bound.isEmpty() || !types.get(i).equals(bound + "[]".repeat(dimensions))) {
                return false;
            }
        }
        return true;
    }

    public String typeBound(MethodDeclaration method, String name) {
        for (TypeParameter type : method.getTypeParameters()) {
            if (!type.getNameAsString().equals(name)) {
                continue;
            }
            if (type.getTypeBound().isEmpty()) {
                return ProjectDeclarations.of(method).find("Object", method).isPresent() ? "" : "Object";
            }
            ClassOrInterfaceType bound = type.getTypeBound().get(0);
            if (type.getTypeBound().size() > 1 || bound.getTypeArguments().isPresent()
                    || method.getTypeParameters().stream().anyMatch(other -> other.getName().equals(bound.getName()))) {
                return "";
            }
            return bound.getNameAsString();
        }
        return name;
    }

    private boolean exactParameters(MethodDeclaration method, List<String> types) {
        if (method.getParameters().size() != types.size()) {
            return false;
        }
        for (int i = 0; i < types.size(); i++) {
            Parameter parameter = method.getParameter(i);
            String name = LocalTypes.typeName(parameter.getType()) + (parameter.isVarArgs() ? "[]" : "");
            if (!name.equals(types.get(i))) {
                return false;
            }
        }
        return true;
    }

    // Решатель может разобрать тот же файл второй раз. На одной строке бывает несколько объявлений.
    public static Optional<String> location(MethodDeclaration method) {
        return method.findCompilationUnit().flatMap(unit -> {
            String file = unit.getStorage().map(CompilationUnit.Storage::getPath)
                    .map(path -> path.toAbsolutePath().normalize().toString())
                    .orElseGet(() -> "unit@" + System.identityHashCode(unit));
            return method.getBegin().map(position -> file + ":" + position.line + ":" + position.column);
        });
    }

    // Имя типа в коде сравниваем по простому имени: так совпадают и короткая, и полная запись
    public boolean isType(Expression expression, String typeName) {
        if (expression.isNameExpr()) {
            return expression.asNameExpr().getNameAsString().equals(typeName);
        }
        return expression.isFieldAccessExpr() && expression.asFieldAccessExpr().getNameAsString().equals(typeName);
    }
}
