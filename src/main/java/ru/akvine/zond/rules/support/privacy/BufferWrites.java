package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.EncodingTransfers;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;

/** Локальные байтовые и символьные буферы. Снимок хранит входные выражения, без копирования содержимого. */
public final class BufferWrites {
    private static final Set<String> WRITES = Set.of("fill", "arraycopy", "getChars", "encode", "decode");
    private final Map<Node, Map<Node, List<Write>>> byMethod = new IdentityHashMap<>();

    public record Write(MethodCallExpr call, Expression input, boolean replaces, boolean partial) {
    }

    public Optional<PrivateValue> current(Expression reference, Node declaration, ArgumentFacts facts,
                                           Supplier<PrivateValue> initial, Function<Expression, PrivateValue> evaluate) {
        if (!buffer(declaration) || !reference.isNameExpr()) {
            return Optional.empty();
        }
        Node root = LocalTypes.aliasRoot(reference).orElse(null);
        Node owner = Nodes.enclosingCallable(reference).orElse(null);
        if (root == null || owner == null || Nodes.isInNestedScope(reference, owner)
                || ConstantValues.isReassigned(root) || root.getParentNode().orElse(null) instanceof FieldDeclaration) {
            return Optional.empty();
        }
        List<Write> operations = byMethod.computeIfAbsent(owner, this::index).get(root);
        if (operations == null) {
            return Optional.empty();
        }
        PrivateValue result = null;
        for (Write write : operations) {
            MethodCallExpr call = write.call();
            if (!precedes(call, reference) || !facts.reachable(call, owner) || disjoint(call, reference, owner)) {
                continue;
            }
            boolean certain = dominates(call, reference);
            PrivateValue added = write.input() == null ? SAFE : evaluate.apply(write.input());
            if (write.partial()) {
                added = added.tentative();
            }
            if (certain && write.replaces()) {
                result = added;
            } else {
                if (result == null) {
                    result = initial.get();
                }
                result = result.or(added.indirect(!certain));
            }
        }
        return Optional.ofNullable(result);
    }

    public boolean buffer(Node declaration) {
        Type type;
        if (declaration instanceof Parameter parameter) {
            type = parameter.getType();
        } else if (declaration instanceof VariableDeclarator variable) {
            type = variable.getType();
        } else {
            return false;
        }
        if (type.isVarType()) {
            return LocalTypes.declaredType(declaration).filter(name -> name.equals("byte[]") || name.equals("char[]")).isPresent();
        }
        return type.isArrayType() && type.asArrayType().getComponentType().isPrimitiveType()
                && switch (type.asArrayType().getComponentType().asPrimitiveType().getType()) {
                    case BYTE, CHAR -> true;
                    default -> false;
                };
    }

    public Map<Node, List<Write>> index(Node owner) {
        Map<Node, List<Write>> result = new IdentityHashMap<>();
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class, method -> WRITES.contains(method.getNameAsString()))) {
            if (call.getEnd().isEmpty() || Nodes.isInNestedScope(call, owner)) {
                continue;
            }
            int target = targetIndex(call);
            if (target < 0 || !Nodes.unwrap(call.getArgument(target)).isNameExpr()) {
                continue;
            }
            Node root = LocalTypes.aliasRoot(call.getArgument(target)).orElse(null);
            if (root == null) {
                continue;
            }
            Write write = write(call, root);
            if (write != null) {
                result.computeIfAbsent(root, unused -> new ArrayList<>()).add(write);
            }
        }
        result.values().forEach(entries -> entries.sort(Comparator.comparing(entry -> entry.call().getEnd().orElseThrow())));
        return result;
    }

    public int targetIndex(MethodCallExpr method) {
        int count = method.getArguments().size();
        return switch (method.getNameAsString()) {
            case "encode", "decode" -> count == 2 ? 1 : -1;
            case "fill" -> count == 2 || count == 4 ? 0 : -1;
            case "arraycopy" -> count == 5 ? 2 : -1;
            case "getChars" -> count == 4 ? 2 : -1;
            default -> -1;
        };
    }

    public Write write(MethodCallExpr call, Node root) {
        return switch (call.getNameAsString()) {
            case "encode", "decode" -> EncodingTransfers.of(call).kind() == EncodingTransfers.Kind.COUNT
                    ? new Write(call, call.getArgument(0), false, false) : null;
            case "getChars" -> characters(call);
            case "fill" -> fill(call, root);
            case "arraycopy" -> copy(call, root);
            default -> null;
        };
    }

    public Write characters(MethodCallExpr call) {
        Expression source = call.getScope().orElse(null);
        if (source == null || !LibraryTypes.matches(source, Set.of("String", "StringBuilder", "StringBuffer"))
                || TextDisclosure.same(call.getArgument(0), call.getArgument(1))) {
            return null;
        }
        boolean all = TextDisclosure.zero(call.getArgument(0)) && TextDisclosure.length(call.getArgument(1), source);
        return new Write(call, source, false, !all);
    }

    public Write copy(MethodCallExpr call, Node root) {
        if (!LibrarySymbols.on(call, "java.lang.System") || TextDisclosure.zero(call.getArgument(4))) {
            return null;
        }
        boolean complete = TextDisclosure.zero(call.getArgument(3)) && length(call.getArgument(4), root);
        return new Write(call, call.getArgument(0), complete, !TextDisclosure.zero(call.getArgument(1)));
    }

    public Write fill(MethodCallExpr call, Node root) {
        if (!LibrarySymbols.on(call, "java.util.Arrays")) {
            return null;
        }
        boolean whole = call.getArguments().size() == 2
                || TextDisclosure.zero(call.getArgument(1)) && length(call.getArgument(2), root);
        Expression fill = call.getArgument(call.getArguments().size() - 1);
        return new Write(call, ConstantValues.evaluate(fill).isPresent() ? null : fill, whole, !whole);
    }

    public boolean length(Expression limit, Node root) {
        return Nodes.unwrap(limit) instanceof FieldAccessExpr field && field.getNameAsString().equals("length")
                && LocalTypes.aliasRoot(field.getScope()).orElse(null) == root;
    }

    public boolean precedes(MethodCallExpr call, Expression read) {
        return call.getEnd().isPresent() && read.getBegin().isPresent()
                && call.getEnd().get().isBefore(read.getBegin().get());
    }

    public boolean dominates(MethodCallExpr call, Expression read) {
        Node parent = call.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator variable) {
            parent = variable.getParentNode().flatMap(Node::getParentNode).orElse(null);
        }
        return parent instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) instanceof BlockStmt block
                && Nodes.isInside(read, block);
    }

    public boolean disjoint(Node write, Node read, Node owner) {
        for (Node node = write; node != null && node != owner; node = node.getParentNode().orElse(null)) {
            if (node.getParentNode().orElse(null) instanceof IfStmt branch && branch.getElseStmt().isPresent()) {
                Node alternative = branch.getElseStmt().get();
                if (node == alternative && Nodes.isInside(read, branch.getThenStmt())
                        || node == branch.getThenStmt() && Nodes.isInside(read, alternative)) {
                    return true;
                }
            }
        }
        return false;
    }
}
