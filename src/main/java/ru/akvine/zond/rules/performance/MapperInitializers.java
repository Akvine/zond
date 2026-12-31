package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.MapperLifetime.Frequency;
import ru.akvine.zond.rules.performance.MapperLifetime.Use;
import ru.akvine.zond.rules.support.ConstructorSelection;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Инициализаторы и делегирующие конструкторы выполняются при создании каждого экземпляра своего класса. */
public final class MapperInitializers {
    private final List<SourceFile> files;
    private final RepeatedExecutions executions;
    private Map<String, List<Expression>> constructions;

    public MapperInitializers(List<SourceFile> files, RepeatedExecutions executions) {
        this.files = files;
        this.executions = executions;
    }

    public Use instanceUse(Node scope, TypeDeclaration<?> owner) {
        if (scope instanceof FieldDeclaration field && field.isStatic()
                || scope instanceof InitializerDeclaration initializer && initializer.isStatic()) {
            return null;
        }
        if (!(scope instanceof FieldDeclaration || scope instanceof InitializerDeclaration
                || scope instanceof ConstructorDeclaration || scope instanceof CompactConstructorDeclaration)) {
            return null;
        }
        for (Expression call : constructions(owner.getNameAsString())) {
            ClassOrInterfaceType type = MethodReferences.constructedType(call);
            if (type == null || ProjectClasses.of(files).resolveType(type).orElse(null) != owner
                    || !initializes(scope, owner, call) || !RepeatedExecutions.active(call)) {
                continue;
            }
            if (executions.repeated(call)) {
                return new Use(Frequency.ELEMENT, call, true);
            }
            if (!(call instanceof MethodReferenceExpr)) {
                Optional<RepeatedExecutions.Origin> origin = executions.throughCaller(call);
                if (origin.isPresent()) {
                    return MapperLifetime.repeated(origin.get());
                }
            }
        }
        return null;
    }

    public static boolean initializes(Node scope, TypeDeclaration<?> owner, Expression call) {
        if (!(scope instanceof ConstructorDeclaration constructor)) {
            return true;
        }
        List<ConstructorDeclaration> candidates = owner.getConstructors();
        if (!(call instanceof ObjectCreationExpr creation)) {
            return candidates.size() == 1;
        }
        ConstructorDeclaration current = ConstructorSelection.choose(candidates, creation.getArguments()).orElse(null);
        for (int step = 0; current != null && step < candidates.size(); step++) {
            if (current == constructor) {
                return true;
            }
            if (current.getBody().getStatements().isEmpty()
                    || !(current.getBody().getStatement(0) instanceof ExplicitConstructorInvocationStmt invocation)
                    || !invocation.isThis()) {
                return false;
            }
            current = ConstructorSelection.choose(candidates, invocation.getArguments()).orElse(null);
        }
        return false;
    }

    /** Индекс строится один раз, только когда встретился объект в конструкторе или поле. */
    public List<Expression> constructions(String name) {
        if (constructions == null) {
            constructions = new HashMap<>();
            for (SourceFile file : files) {
                for (ObjectCreationExpr creation : file.nodesOf(ObjectCreationExpr.class)) {
                    constructions.computeIfAbsent(creation.getType().getNameAsString(), key -> new ArrayList<>()).add(creation);
                }
                for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
                    ClassOrInterfaceType type = MethodReferences.constructedType(reference);
                    if (type != null) {
                        constructions.computeIfAbsent(type.getNameAsString(), key -> new ArrayList<>()).add(reference);
                    }
                }
            }
        }
        return constructions.getOrDefault(name, List.of());
    }

}
