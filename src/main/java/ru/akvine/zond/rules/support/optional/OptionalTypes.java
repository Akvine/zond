package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConcreteReceiver;
import ru.akvine.zond.rules.support.CreatedFields;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;
import java.util.Set;

/** Резервный вывод типа в неполном проекте, когда библиотека или часть classpath недоступна. */
public final class OptionalTypes {
    private static final Set<String> TYPES = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");
    private static final Set<String> TRANSFORMS = Set.of("map", "flatMap", "filter", "or");
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "TreeMap", "LinkedHashMap", "SortedMap",
            "NavigableMap", "ConcurrentMap", "ConcurrentHashMap", "EnumMap", "WeakHashMap", "IdentityHashMap");
    private static final Set<String> FACTORIES = Set.of("empty", "of", "ofNullable");

    private OptionalTypes() {
    }

    public static Optional<String> typeOf(Expression receiver) {
        return resolve(Nodes.unwrap(receiver), 0);
    }

    public static Optional<String> resolve(Expression value, int depth) {
        if (depth >= 8) {
            return Optional.empty();
        }
        Optional<String> inferred = LocalTypes.typeOf(value);
        if (inferred.isPresent()) {
            return inferred;
        }
        if (value instanceof ConditionalExpr choice) {
            Optional<String> positive = resolve(Nodes.unwrap(choice.getThenExpr()), depth + 1);
            return positive.filter(TYPES::contains)
                    .filter(name -> resolve(Nodes.unwrap(choice.getElseExpr()), depth + 1).filter(name::equals).isPresent());
        }
        if (value instanceof ArrayAccessExpr access) {
            return LibraryTypes.declared(access.getName()).flatMap(Type::toArrayType)
                    .map(array -> array.getComponentType()).flatMap(OptionalTypes::jdkOptional);
        }
        if (value instanceof FieldAccessExpr field) {
            return ConcreteReceiver.field(field).map(VariableDeclarator::getType).flatMap(OptionalTypes::jdkOptional);
        }
        if (!(value instanceof MethodCallExpr call)) {
            return Optional.empty();
        }
        String method = call.getNameAsString();
        if (call.getArguments().isEmpty() && call.getScope().isPresent()) {
            Expression receiver = call.getScope().get();
            if (method.equals("get") && LibraryTypes.isType(receiver, "java.util.concurrent.atomic.AtomicReference")) {
                return LibraryTypes.declared(receiver).flatMap(type -> LibraryTypes.argument(type, 0))
                        .flatMap(OptionalTypes::jdkOptional);
            }
            Optional<String> type = CreatedFields.component(call).map(Parameter::getType).flatMap(OptionalTypes::jdkOptional);
            if (type.isPresent()) {
                return type;
            }
        }
        if (call.getScope().isPresent() && (method.equals("get") && call.getArguments().size() == 1
                || method.equals("getOrDefault") && call.getArguments().size() == 2
                || (method.equals("getFirst") || method.equals("getLast")) && call.getArguments().isEmpty())) {
            Expression receiver = Nodes.unwrap(call.getScope().get());
            Optional<String> type = element(receiver, method);
            if (type.isPresent()) {
                return type;
            }
        }
        if (FACTORIES.contains(method)) {
            for (String type : TYPES) {
                if (LibrarySymbols.on(call, "java.util." + type)) {
                    return Optional.of(type);
                }
            }
        }
        if (TRANSFORMS.contains(method) && call.getArguments().size() == 1 && call.getScope().isPresent()) {
            Expression previous = Nodes.unwrap(call.getScope().get());
            if (resolve(previous, depth + 1).filter("Optional"::equals).isPresent()
                    && LibraryTypes.compatible(previous, "Optional", "java.util.Optional")) {
                return Optional.of("Optional");
            }
        }
        MethodDeclaration target = CallFrame.declared(call);
        return target != null && OptionalResults.returnsOptional(target)
                ? Optional.of(LocalTypes.typeName(target.getType())) : Optional.empty();
    }

    public static Optional<String> element(Expression receiver, String method) {
        if (!method.equals("getOrDefault")) {
            Optional<String> list = ElementTypes.listElement(receiver).flatMap(OptionalTypes::jdkOptional);
            if (list.isPresent()) {
                return list;
            }
        }
        if ((method.equals("get") || method.equals("getOrDefault")) && LibraryTypes.matches(receiver, MAPS)) {
            return LibraryTypes.declared(receiver).flatMap(type -> LibraryTypes.argument(type, 1))
                    .flatMap(OptionalTypes::jdkOptional);
        }
        return Optional.empty();
    }

    public static Optional<String> jdkOptional(Type type) {
        String name = LocalTypes.typeName(type);
        return TYPES.contains(name) && LibraryTypes.compatible(type, "java.util." + name)
                ? Optional.of(name) : Optional.empty();
    }
}
