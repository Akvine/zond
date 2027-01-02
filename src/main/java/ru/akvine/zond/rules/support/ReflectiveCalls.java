package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Связывает обращения через Class и MethodHandles с объявлениями. Не загружает классы проверяемого проекта. */
public final class ReflectiveCalls {
    private static final SourceIndexes.Key<ReflectiveCalls> KEY = new SourceIndexes.Key<>();
    private static final DataKey<Boolean> EXTERNAL = new DataKey<>() {};
    private static final Set<String> CLASS = Set.of("getDeclaredMethod", "getMethod");
    private static final Set<String> HANDLES = Set.of("findStatic", "findVirtual", "findSpecial");

    private final Map<MethodCallExpr, List<MethodDeclaration>> targets = new IdentityHashMap<>(1);
    private final Set<Node> bound = Collections.newSetFromMap(new IdentityHashMap<>(1));

    public static ReflectiveCalls of(SourceFile source) {
        return source.indexed(KEY, ReflectiveCalls::new);
    }

    public ReflectiveCalls(SourceFile source) {
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            String operation = call.getNameAsString();
            if (CLASS.contains(operation) && !call.getArguments().isEmpty() && call.getScope().isPresent()) {
                resolve(call, call.getScope().orElseThrow(), 0, false);
            } else if (HANDLES.contains(operation) && call.getArguments().size() >= 3) {
                resolve(call, call.getArgument(0), 1, true);
            } else if (ProgrammaticCallbacks.registers(operation)) {
                List<MethodDeclaration> methods = ProgrammaticCallbacks.targets(call);
                if (!methods.isEmpty()) {
                    targets.put(call, methods);
                    markBound(call.getArgument(0));
                }
            }
        }
    }

    public void resolve(MethodCallExpr call, Expression receiver, int index, boolean handle) {
        TypeDeclaration<?> owner = owner(receiver);
        if (owner == null) {
            return;
        }
        Expression name = call.getArgument(index);
        String method = ConstantValues.evaluate(name).filter(String.class::isInstance).map(String.class::cast).orElse("");
        if (method.isEmpty()) {
            return;
        }
        String operation = call.getNameAsString();
        List<MethodDeclaration> candidates = new ArrayList<>(DeclaredMembers.of(owner).methods(method));
        if (!operation.equals("getDeclaredMethod")) {
            for (TypeDeclaration<?> parent : ProjectDeclarations.of(owner).ancestors(owner)) {
                for (MethodDeclaration declaration : DeclaredMembers.of(parent).methods(method)) {
                    if (!declaration.isPrivate()) {
                        candidates.add(declaration);
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        ReflectionSignature signature = handle
                ? ReflectionSignature.methodType(call.getArgument(2)) : ReflectionSignature.from(call, 1);
        List<MethodDeclaration> matching = candidates.stream()
                .filter(candidate -> !handle || candidate.isStatic() == operation.equals("findStatic"))
                .filter(candidate -> signature == null || signature.matches(candidate)).toList();
        targets.put(call, matching.isEmpty() ? List.copyOf(candidates) : matching);
        markBound(name);
    }

    public void markBound(Expression name) {
        Expression original = ConstantOperations.stableSource(name);
        if (original instanceof StringLiteralExpr) {
            bound.add(original);
        }
    }

    public static TypeDeclaration<?> owner(Expression receiver) {
        Expression value = ConstantOperations.stableSource(receiver);
        ProjectDeclarations declarations = ProjectDeclarations.of(value);
        if (value instanceof ClassExpr literal && literal.getType().isClassOrInterfaceType()) {
            ClassOrInterfaceType type = literal.getType().asClassOrInterfaceType();
            return declarations.find(type.getNameWithScope(), literal).orElse(null);
        }
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("forName")
                && !call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.lang.Class")) {
            return ConstantValues.evaluate(call.getArgument(0)).filter(String.class::isInstance).map(String.class::cast)
                    .flatMap(name -> declarations.find(name.replace('$', '.'), call)).orElse(null);
        }
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("getClass")
                && call.getScope().isPresent() && call.getArguments().isEmpty()) {
            Expression instance = LocalTypes.initialExpression(call.getScope().orElseThrow());
            if (instance.isObjectCreationExpr() && instance.asObjectCreationExpr().getAnonymousClassBody().isEmpty()) {
                String type = instance.asObjectCreationExpr().getType().getNameWithScope();
                return declarations.find(type, instance).orElse(null);
            }
        }
        return null;
    }

    public List<MethodDeclaration> targets(MethodCallExpr site) {
        return targets.getOrDefault(site, List.of());
    }

    public boolean bound(StringLiteralExpr literal) {
        return bound.contains(literal);
    }

    /** Локальное правило о приватных методах не видит вызовов из другого файла. Для графа сохраняем само ребро. */
    public void markExternal(SourceFile source) {
        for (List<MethodDeclaration> methods : targets.values()) {
            for (MethodDeclaration method : methods) {
                if (method.isPrivate() && method.findCompilationUnit().orElse(null) != source.unit()) {
                    method.setData(EXTERNAL, true);
                }
            }
        }
    }

    public static boolean external(MethodDeclaration method) {
        return method.containsData(EXTERNAL);
    }
}
