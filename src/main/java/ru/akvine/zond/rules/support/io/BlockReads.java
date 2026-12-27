package ru.akvine.zond.rules.support.io;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.AssertStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Поток может вернуть только часть запрошенного объёма. Проверка длины и дочитывание имеют разные эффекты. */
public record BlockReads(List<Problem> problems) {
    public enum Kind {
        REJECTED, WHOLE_ARRAY, SKIPPED
    }

    public record Problem(Kind kind, MethodCallExpr call) {
    }

    public static void report(Review scan, Kind kind, String detail) {
        BlockReads reads = scan.context().indexes().module(BlockReads.class, () -> build(scan));
        reads.problems().stream().filter(problem -> problem.kind() == kind)
                .forEach(problem -> scan.report(problem.call(), detail));
    }

    private static BlockReads build(Review scan) {
        List<Problem> result = new ArrayList<>();
        scan.calls("read", "skip", "skipBytes").filter(call -> !call.getArguments().isEmpty())
                .filter(IoTypes::source).filter(call -> !IoTypes.inMemory(call) && !TestClasses.isInside(call))
                .forEach(call -> Evidence.method(call).filter(method -> !ConstantValues.isUnreachable(call, method))
                        .ifPresent(method -> new Read(method, call).check(result)));
        return new BlockReads(List.copyOf(result));
    }

    public static final class Read {
        private static final Set<String> VALIDATORS = Set.of("isTrue", "checkState", "checkArgument", "assertTrue",
                "state", "verify", "assertFalse", "require", "requireTrue");
        private final MethodDeclaration method;
        private final MethodCallExpr call;
        private final Expression array;
        private final ValueOrigins values;
        private final Node loop;
        private final Expression count;

        private Read(MethodDeclaration method, MethodCallExpr call) {
            this.method = method;
            this.call = call;
            this.values = new ValueOrigins(method);
            this.array = call.getArgument(0);
            this.loop = Nodes.enclosingLoop(call).orElse(null);
            this.count = requested();
        }

        public void check(List<Problem> result) {
            if (Evidence.named(call, "skip", "skipBytes")) {
                if (Evidence.discarded(call) && ValueOrigins.number(array) != 0 && !repeated()
                        && consumedAfterSkip()) {
                    result.add(new Problem(Kind.SKIPPED, call));
                }
                return;
            }
            if (!arrayArgument() || count != null && ValueOrigins.number(count) == 0) {
                return;
            }
            if (requiresFullBlock()) {
                result.add(new Problem(Kind.REJECTED, call));
            } else if (usesWholeArray()) {
                result.add(new Problem(Kind.WHOLE_ARRAY, call));
            }
        }

        private boolean repeated() {
            return loop != null && Nodes.isInside(loop, method);
        }

        private boolean consumedAfterSkip() {
            Expression input = call.getScope().orElseThrow();
            for (MethodCallExpr use : method.findAll(MethodCallExpr.class)) {
                if (!Evidence.before(call, use) || use.getScope().filter(scope -> values.same(input, scope)).isEmpty()
                        || !straightPath(use)) {
                    continue;
                }
                if (Evidence.named(use, "reset", "seek", "close")) {
                    return false;
                }
                if (use.getNameAsString().startsWith("read") || Evidence.named(use, "transferTo")) {
                    return true;
                }
            }
            return false;
        }

        private boolean arrayArgument() {
            if (call.getArguments().size() == 3) {
                return true;
            }
            if (call.getArguments().size() != 1) {
                return false;
            }
            Expression original = values.source(array);
            return original instanceof ArrayCreationExpr creation && creation.getLevels().size() == 1
                    || LocalTypes.typeOf(array).filter(type -> type.equals("byte[]") || type.equals("char[]")).isPresent();
        }

        private Expression requested() {
            if (call.getArguments().size() == 3 && !lengthOfArray(values.source(call.getArgument(2)))) {
                return call.getArgument(2);
            }
            if (values.source(array) instanceof ArrayCreationExpr creation && creation.getLevels().size() == 1) {
                return creation.getLevels().get(0).getDimension().orElse(null);
            }
            return null;
        }

        private boolean lengthOfArray(Expression size) {
            return size instanceof FieldAccessExpr field && field.getNameAsString().equals("length")
                    && values.same(array, field.getScope());
        }

        private boolean expected(Expression length) {
            Expression size = Nodes.unwrap(length);
            if (lengthOfArray(size) && (call.getArguments().size() == 1
                    || lengthOfArray(values.source(call.getArgument(2))))) {
                return true;
            }
            if (count == null) {
                return false;
            }
            long known = ValueOrigins.number(count);
            return known != Long.MIN_VALUE && known == ValueOrigins.number(size)
                    || values.same(count, size) || Evidence.same(count, size);
        }

        private boolean requiresFullBlock() {
            if (repeated() || count != null && ValueOrigins.number(count) == 1) {
                return false;
            }
            for (BinaryExpr comparison : method.findAll(BinaryExpr.class)) {
                if (!straightPath(comparison) || !distinguishesFullSize(comparison)) {
                    continue;
                }
                Node parent = ValueOrigins.parent(comparison);
                if (parent instanceof AssertStmt && fullWhenTrue(comparison)
                        || parent instanceof MethodCallExpr guard && VALIDATORS.contains(guard.getNameAsString())
                        && !guard.getArguments().isEmpty() && Nodes.unwrap(guard.getArgument(0)) == comparison
                        && fullWhenTrue(comparison) != Evidence.named(guard, "assertFalse")) {
                    return true;
                }
                if (parent instanceof IfStmt branch && rejectsShortBlock(branch, comparison)) {
                    return true;
                }
            }
            return false;
        }

        // Сравнение должно различать полный и неполный блок. Например, n <= length допускает оба.
        private boolean distinguishesFullSize(BinaryExpr test) {
            boolean left = values.source(test.getLeft()) == call && expected(test.getRight());
            if (!left && (values.source(test.getRight()) != call || !expected(test.getLeft()))) {
                return false;
            }
            return switch (test.getOperator()) {
                case EQUALS, NOT_EQUALS -> true;
                case LESS, GREATER_EQUALS -> left;
                case GREATER, LESS_EQUALS -> !left;
                default -> false;
            };
        }

        private boolean fullWhenTrue(BinaryExpr test) {
            return switch (test.getOperator()) {
                case EQUALS, GREATER_EQUALS, LESS_EQUALS -> true;
                default -> false;
            };
        }

        private boolean rejectsShortBlock(IfStmt branch, BinaryExpr test) {
            if (!fullWhenTrue(test)) {
                return rejects(branch.getThenStmt());
            }
            if (branch.getElseStmt().isPresent()) {
                return branch.getElseStmt().filter(Read::rejects).isPresent();
            }
            return exits(branch.getThenStmt()) && method.findAll(ThrowStmt.class).stream()
                    .anyMatch(failure -> Evidence.before(branch, failure) && straightPath(failure)
                            && !Branches.guardedBeforeOnNormalPath(failure, branch));
        }

        private static boolean rejects(Statement statement) {
            if (statement.isBlockStmt()) {
                return statement.asBlockStmt().getStatements().getLast().filter(Read::rejects).isPresent();
            }
            if (statement instanceof ReturnStmt result) {
                return result.getExpression().map(Nodes::unwrap).filter(value -> value.isNullLiteralExpr()
                        || ConstantValues.condition(value).filter(flag -> !flag).isPresent()
                        || ValueOrigins.number(value) == -1).isPresent();
            }
            return statement.isThrowStmt();
        }

        private static boolean exits(Statement statement) {
            return statement.isThrowStmt() || statement.isReturnStmt() || statement.isBlockStmt()
                    && statement.asBlockStmt().getStatements().getLast().filter(Read::exits).isPresent();
        }

        private boolean usesWholeArray() {
            if (array.isArrayCreationExpr() || alreadyFilled()) {
                return false;
            }
            for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
                if (afterRead(exit) && exit.getExpression().filter(value -> values.same(array, value)).isPresent()) {
                    return true;
                }
            }
            for (ObjectCreationExpr use : method.findAll(ObjectCreationExpr.class)) {
                if (afterRead(use) && !use.getArguments().isEmpty() && values.same(array, use.getArgument(0))
                        && use.getArguments().size() <= 2 && Set.of("String", "ByteArrayInputStream",
                                "CharArrayReader").contains(use.getType().getNameAsString())) {
                    return true;
                }
            }
            for (MethodCallExpr use : method.findAll(MethodCallExpr.class)) {
                if (!afterRead(use) || use.getArguments().isEmpty() || !values.same(array, use.getArgument(0))) {
                    continue;
                }
                if (Evidence.named(use, "write", "writeBytes", "append", "update", "put", "wrap")
                        && (use.getArguments().size() == 1 || use.getArguments().size() == 3
                        && ValueOrigins.number(use.getArgument(1)) == 0 && expected(use.getArgument(2)))) {
                    return true;
                }
            }
            return false;
        }

        private boolean afterRead(Node use) {
            return Evidence.before(call, use) && straightPath(use)
                    && (!repeated() || Nodes.isInside(use, loop)) && !guardedBySize(use);
        }

        private boolean guardedBySize(Node use) {
            for (IfStmt branch : method.findAll(IfStmt.class)) {
                if (!(Nodes.unwrap(branch.getCondition()) instanceof BinaryExpr test) || !distinguishesFullSize(test)
                        || !straightPath(branch)) {
                    continue;
                }
                boolean full = fullWhenTrue(test);
                if (full && Nodes.isInside(use, branch.getThenStmt())
                        || !full && branch.getElseStmt().filter(other -> Nodes.isInside(use, other)).isPresent()) {
                    return true;
                }
                if (Evidence.before(branch, use) && !Nodes.isInside(use, branch)
                        && !Branches.guardedBeforeOnNormalPath(branch, use)
                        && (full ? branch.getElseStmt().filter(Read::exits).isPresent() : exits(branch.getThenStmt()))) {
                    return true;
                }
            }
            return false;
        }

        private boolean alreadyFilled() {
            return method.findAll(MethodCallExpr.class).stream()
                    .filter(other -> other != call && !other.getArguments().isEmpty()
                            && Evidence.named(other, "readFully", "readNBytes", "read", "fill"))
                    .anyMatch(other -> Evidence.before(call, other) && straightPath(other)
                            && values.same(other.getArgument(0), array));
        }

        private boolean straightPath(Node use) {
            return !Nodes.isInNestedScope(use, method) && !ConstantValues.isUnreachable(use, method)
                    && !Branches.areExclusive(call, use);
        }
    }
}
