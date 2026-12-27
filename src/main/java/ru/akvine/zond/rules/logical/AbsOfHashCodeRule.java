package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class AbsOfHashCodeRule extends AbstractRule {
    private static final String ABS = "abs";

    private static final String HASH_CODE = "com.google.common.hash.HashCode";
    private static final Set<String> NARROW_HASHES = Set.of("murmur3_32", "murmur3_32_fixed", "crc32", "crc32c", "adler32");
    private static final Set<String> INT_RESULTS = Set.of("hashCode", "identityHashCode", "hash", "nextInt", "asInt");
    private static final Set<String> NORMALIZATIONS = Set.of("abs", "floorMod", "signum", "compare", "max", "min");
    private static final Set<String> RANDOM_TYPES = Set.of("Random", "SecureRandom", "ThreadLocalRandom",
            "SplittableRandom", "RandomGenerator");

    @Override
    public String code() {
        return RuleCodes.ABS_OF_HASH_CODE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет переполнение Math.abs, отрицательные индексы и смещённое распределение случайных остатков";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (call.getArguments().size() == 1 && call.getNameAsString().equals(ABS)
                    && (LibrarySymbols.on(call, "java.lang.Math") || LibrarySymbols.on(call, "java.lang.StrictMath"))
                    && mayOverflow(call.getArgument(0)) && !safeRemainder(call)
                    && Nodes.enclosingCallable(call).filter(owner -> ConstantValues.isUnreachable(call, owner)).isEmpty()) {
                violations.add(violation(sourceFile, call, "В '" + call
                        + "' модуль минимального значения int или long остаётся отрицательным."
                        + " Для индекса используйте Math.floorMod(value, n)"));
            }
        }
        for (BinaryExpr mod : sourceFile.nodesOf(BinaryExpr.class)) {
            if (biasedRandomRemainder(mod)) {
                violations.add(violation(sourceFile, mod, "Остаток '" + mod
                        + "' может быть отрицательным и распределён неравномерно. Для равномерной выборки от 0"
                        + " до верхней границы без её включения передайте границу генератору.")
                        .withLevel(ErrorLevel.MINOR));
            }
        }
        for (ArrayAccessExpr access : sourceFile.nodesOf(ArrayAccessExpr.class)) {
            Expression index = Nodes.unwrap(access.getIndex());
            Expression formula = index;
            if (index.isNameExpr()) {
                formula = LocalTypes.stableLocal(index).flatMap(variable -> variable.getInitializer())
                        .map(Nodes::unwrap).orElse(index);
                if (access.findAncestor(IfStmt.class).isPresent()
                        || !immediatelyUsed(index, access)) {
                    continue;
                }
            }
            if (formula instanceof BinaryExpr mod && mod.getOperator() == BinaryExpr.Operator.REMAINDER
                    && isFullRange(mod.getLeft()) && ConstantValues.evaluate(mod.getRight())
                    .filter(value -> value.equals(1L) || value.equals(-1L)).isEmpty()) {
                violations.add(violation(sourceFile, access, "Остаток '" + mod
                        + "' может быть отрицательным индексом массива. Используйте Math.floorMod(value, n)"));
            }
        }
        return violations;
    }

    private boolean mayOverflow(Expression argument) {
        Expression value = LocalTypes.initialExpression(argument);
        String formalType = LocalTypes.typeOf(argument).orElse("");
        if (formalType.equals("float") || formalType.equals("Float")
                || formalType.equals("double") || formalType.equals("Double")) {
            return false;
        }
        boolean wide = formalType.equals("long") || formalType.equals("Long");
        if (isFullRange(value)) {
            if (wide && Nodes.unwrap(value) instanceof MethodCallExpr call && INT_RESULTS.contains(call.getNameAsString())) {
                return false;
            }
            return !excludedMinimum(argument);
        }
        if (!(ConstantValues.evaluate(value).orElse(null) instanceof Long constant)) {
            return false;
        }
        return constant == Long.MIN_VALUE || constant == Integer.MIN_VALUE && !wide
                && (ConstantValues.intWidth(value) || LibrarySymbols.constantOwner(value, "java.lang.Integer"));
    }

    private boolean excludedMinimum(Expression argument) {
        Node declared = LocalTypes.findDeclaration(argument).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)) {
            return false;
        }
        String type = LocalTypes.typeOf(argument).orElse("");
        long lower = type.equals("long") || type.equals("Long") ? Long.MIN_VALUE : Integer.MIN_VALUE;
        return Guards.guardedByBranch(argument, (test, truth) -> {
            if (!(test instanceof BinaryExpr relation)) {
                return false;
            }
            boolean first = LocalTypes.findDeclaration(relation.getLeft()).orElse(null) == declared;
            if (!first && LocalTypes.findDeclaration(relation.getRight()).orElse(null) != declared) {
                return false;
            }
            Expression point = first ? relation.getRight() : relation.getLeft();
            if (!(ConstantValues.evaluate(point).orElse(null) instanceof Long limit)) {
                return false;
            }
            BinaryExpr.Operator op = first ? relation.getOperator() : ShiftBounds.reverse(relation.getOperator());
            return switch (truth ? op : ShiftBounds.negate(op)) {
                case NOT_EQUALS -> limit == lower;
                case GREATER -> limit >= lower;
                case GREATER_EQUALS -> limit > lower;
                default -> false;
            };
        });
    }

    public boolean immediatelyUsed(Expression index, ArrayAccessExpr access) {
        Statement use = access.findAncestor(Statement.class).orElse(null);
        if (use == null || !(use.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        int position = block.getStatements().indexOf(use);
        return position > 0 && LocalTypes.stableLocal(index)
                .filter(variable -> Nodes.isInside(variable, block.getStatement(position - 1))).isPresent();
    }

    // MIN_VALUE кратно степени двойки. Даже при переполнении abs остаток в таком случае равен нулю.
    public boolean safeRemainder(MethodCallExpr call) {
        Expression value = call;
        while (value.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            value = parent;
        }
        if (!(value.getParentNode().orElse(null) instanceof BinaryExpr mod)
                || mod.getOperator() != BinaryExpr.Operator.REMAINDER || mod.getLeft() != value) {
            return false;
        }
        return ConstantValues.evaluate(mod.getRight()).filter(Long.class::isInstance).map(Long.class::cast)
                .filter(n -> n > 0 && n <= (1L << 31) && Long.bitCount(n) == 1).isPresent();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Сигнализируем о передаче необработанного остатка. Индексы проверяет отдельная проверка.
    public boolean biasedRandomRemainder(BinaryExpr mod) {
        if (mod.getOperator() != BinaryExpr.Operator.REMAINDER
                || !(Nodes.unwrap(mod.getLeft()) instanceof MethodCallExpr call) || !randomValue(call)) {
            return false;
        }
        Expression usage = mod;
        while (usage.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            usage = parent;
        }
        if (!(usage.getParentNode().orElse(null) instanceof ReturnStmt)
                && !(usage.getParentNode().orElse(null) instanceof MethodCallExpr sink
                && !NORMALIZATIONS.contains(sink.getNameAsString()))) {
            return false;
        }
        return ConstantValues.evaluate(mod.getRight()).filter(Long.class::isInstance).map(Long.class::cast)
                .filter(n -> n > 1 && Long.bitCount(n) != 1
                        && (call.getNameAsString().equals("nextLong") || n <= Integer.MAX_VALUE)).isPresent();
    }

    public boolean randomValue(MethodCallExpr call) {
        String name = call.getNameAsString();
        return (name.equals("nextInt") || name.equals("nextLong")) && call.getArguments().isEmpty()
                && call.getScope().filter(scope -> LibraryTypes.matches(scope, RANDOM_TYPES)).isPresent();
    }

    public boolean fullWidthHash(MethodCallExpr conversion) {
        if (!conversion.getArguments().isEmpty() || conversion.getScope().isEmpty()) {
            return false;
        }
        Expression hash = Nodes.unwrap(conversion.getScope().get());
        if (!LibraryTypes.isType(hash, HASH_CODE)) {
            return false;
        }
        // padToLong дополняет 32-битный хеш нулями, знаковый бит long остаётся нулём.
        Expression origin = initializer(hash);
        if (origin instanceof MethodCallExpr factory && !conversion.getNameAsString().equals("asInt")) {
            if (factory.getNameAsString().equals("fromInt")
                    && factory.getScope().filter(scope -> MethodCalls.isType(scope, "HashCode")).isPresent()) {
                return false;
            }
            if (factory.getScope().orElse(null) instanceof MethodCallExpr function
                    && NARROW_HASHES.contains(function.getNameAsString())
                    && MethodCalls.isStaticCallOn(function, "com.google.common.hash.Hashing")) {
                return false;
            }
        }
        return true;
    }

    public Expression initializer(Expression value) {
        return LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap).orElse(value);
    }

    public boolean fullWidthUuid(MethodCallExpr call) {
        Expression uuid = call.getScope().orElse(null);
        if (uuid == null || !call.getArguments().isEmpty() || !LibraryTypes.isType(uuid, "java.util.UUID")) {
            return false;
        }
        // У UUID версии 4 в старшем слове зафиксированы биты версии. Long.MIN_VALUE там невозможен.
        return !call.getNameAsString().equals("getMostSignificantBits")
                || !(initializer(uuid) instanceof MethodCallExpr factory)
                || !factory.getNameAsString().equals("randomUUID")
                || !MethodCalls.isStaticCallOn(factory, "java.util.UUID");
    }

    public boolean isFullRange(Expression argument) {
        if (!(Nodes.unwrap(argument) instanceof MethodCallExpr call)) {
            return false;
        }
        return switch (call.getNameAsString()) {
            case "identityHashCode" -> call.getArguments().size() == 1 && MethodCalls.isStaticCallOn(call, "java.lang.System");
            case "hash" -> MethodCalls.isStaticCallOn(call, "java.util.Objects");
            case "hashCode" -> call.getArguments().isEmpty();
            case "nextInt", "nextLong" -> randomValue(call);
            case "getLeastSignificantBits", "getMostSignificantBits" -> fullWidthUuid(call);
            case "asInt", "asLong", "padToLong" -> fullWidthHash(call);
            default -> false;
        };
    }
}
