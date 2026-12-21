package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.Set;

/** Индекс строится для каждого элемента первого прохода. Map.copyOf отвергает значения null. */
public final class StreamIndexCoverage {
    private static final Set<String> CONSUMERS = Set.of("peek", "map", "forEach", "forEachOrdered", "filter");

    private StreamIndexCoverage() {
    }

    public static boolean contains(MethodCallExpr get) {
        VariableDeclarator snapshot = get.getScope().flatMap(LocalTypes::stableLocal).orElse(null);
        if (snapshot == null || !(snapshot.getInitializer().orElse(null) instanceof MethodCallExpr copy)
                || !copy.getNameAsString().equals("copyOf") || copy.getArguments().size() != 1
                || !MethodCalls.isStaticCallOn(copy, "java.util.Map")) {
            return false;
        }
        VariableDeclarator index = LocalTypes.stableLocal(copy.getArgument(0)).orElse(null);
        LambdaExpr read = get.findAncestor(LambdaExpr.class).orElse(null);
        if (index == null || !emptyIndex(index) || read == null || read.getParameters().size() != 1
                || !(read.getParentNode().orElse(null) instanceof MethodCallExpr consumer)
                || !CONSUMERS.contains(consumer.getNameAsString())
                || !(consumer.getScope().orElse(null) instanceof MethodCallExpr stream)
                || !stream.getNameAsString().equals("stream") || !stream.getArguments().isEmpty()
                || !(stream.getScope().orElse(null) instanceof NameExpr listUse)
                || !(LocalTypes.findDeclaration(listUse).orElse(null) instanceof VariableDeclarator list)
                || !(get.getArgument(0) instanceof MethodCallExpr selector) || !selectsElement(selector, read)) {
            return false;
        }
        String property = PropertyAccess.readProperty(selector).orElse(null);
        ClassOrInterfaceDeclaration item = LibraryTypes.argument(list.getType(), 0)
                .flatMap(type -> ProjectDeclarations.of(list).find(type.asString(), list))
                .filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast).orElse(null);
        if (property == null || item == null || !DirectProperties.directGetter(item, property, selector.getNameAsString())) {
            return false;
        }
        MethodCallExpr put = indexedElements(list, selector.getNameAsString());
        if (put == null || put.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != index) {
            return false;
        }
        BlockStmt block = list.findAncestor(BlockStmt.class).orElse(null);
        return block != null && snapshot.findAncestor(BlockStmt.class).orElse(null) == block
                && index.findAncestor(BlockStmt.class).orElse(null) == block
                && before(list, snapshot) && before(snapshot, read)
                && indexUnchanged(block, index, put, copy)
                && elementsUnchanged(block, list, listUse, selector, read, put);
    }

    private static boolean emptyIndex(VariableDeclarator index) {
        return index.getInitializer().orElse(null) instanceof ObjectCreationExpr creation
                && creation.getAnonymousClassBody().isEmpty() && creation.getArguments().isEmpty()
                && (LibraryTypes.isType(creation.getType(), "java.util.HashMap")
                || LibraryTypes.isType(creation.getType(), "java.util.LinkedHashMap"));
    }

    private static boolean selectsElement(MethodCallExpr getter, LambdaExpr lambda) {
        return getter.getArguments().isEmpty()
                && getter.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == lambda.getParameter(0);
    }

    private static MethodCallExpr indexedElements(VariableDeclarator list, String selector) {
        if (!(list.getInitializer().orElse(null) instanceof MethodCallExpr terminal) || !collectsList(terminal)
                || !(terminal.getScope().orElse(null) instanceof MethodCallExpr peek)
                || !peek.getNameAsString().equals("peek") || peek.getArguments().size() != 1
                || !(peek.getScope().orElse(null) instanceof MethodCallExpr stream)
                || !stream.getNameAsString().equals("stream") || !stream.getArguments().isEmpty()
                || !(peek.getArgument(0) instanceof LambdaExpr write) || write.getParameters().size() != 1
                || !(write.getExpressionBody().orElse(null) instanceof MethodCallExpr put)
                || !put.getNameAsString().equals("put") || put.getArguments().size() != 2
                || !(put.getArgument(0) instanceof MethodCallExpr key) || !key.getNameAsString().equals(selector)
                || !selectsElement(key, write)) {
            return null;
        }
        return put;
    }

    private static boolean collectsList(MethodCallExpr terminal) {
        return terminal.getNameAsString().equals("toList") && terminal.getArguments().isEmpty()
                || terminal.getNameAsString().equals("collect") && terminal.getArguments().size() == 1
                && terminal.getArgument(0) instanceof MethodCallExpr collector
                && collector.getNameAsString().equals("toList") && collector.getArguments().isEmpty()
                && MethodCalls.isStaticCallOn(collector, "java.util.stream.Collectors");
    }

    private static boolean indexUnchanged(BlockStmt block, VariableDeclarator index, MethodCallExpr put, MethodCallExpr copy) {
        return block.findFirst(NameExpr.class, name -> before(name, copy)
                && name != put.getScope().orElse(null)
                && LocalTypes.findDeclaration(name).orElse(null) == index).isEmpty();
    }

    private static boolean elementsUnchanged(BlockStmt block, VariableDeclarator list, NameExpr use,
                                             MethodCallExpr selector, LambdaExpr read, MethodCallExpr put) {
        for (NameExpr name : block.findAll(NameExpr.class)) {
            if (name == use || !before(name, selector)) {
                continue;
            }
            Node declaration = LocalTypes.findDeclaration(name).orElse(null);
            if (declaration == list && !assignsResult(name, use)) {
                return false;
            }
            if (declaration == read.getParameter(0) && !directRead(name)) {
                return false;
            }
        }
        String property = PropertyAccess.readProperty(selector).orElseThrow();
        if (block.findFirst(MethodCallExpr.class, call -> before(put.getArgument(0), call) && before(call, selector)
                && PropertyAccess.writtenProperty(call.getNameAsString()).equals(property)).isPresent()) {
            return false;
        }
        return block.findFirst(AssignExpr.class, assignment -> before(put.getArgument(0), assignment)
                && before(assignment, selector) && assignment.getTarget().isFieldAccessExpr()
                && assignment.getTarget().asFieldAccessExpr().getNameAsString().equals(property)).isEmpty();
    }

    private static boolean assignsResult(NameExpr name, NameExpr use) {
        return name.getParentNode().orElse(null) instanceof AssignExpr assignment && assignment.getTarget() == name
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN && Nodes.isInside(use, assignment.getValue());
    }

    private static boolean directRead(NameExpr name) {
        return name.getParentNode().orElse(null) instanceof MethodCallExpr getter
                && getter.getScope().orElse(null) == name && PropertyAccess.readProperty(getter).isPresent();
    }

    private static boolean before(Node first, Node last) {
        return first.getEnd().flatMap(end -> last.getBegin().map(end::isBefore)).orElse(false);
    }
}
