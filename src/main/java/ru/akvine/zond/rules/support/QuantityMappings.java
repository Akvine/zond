package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Поле amount в DTO может быть количеством позиций, тогда цена и итог заданы отдельно. */
public final class QuantityMappings {
    private final ProjectClasses classes;
    private final Set<ClassOrInterfaceDeclaration> quantities = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<ClassOrInterfaceDeclaration> ambiguous = Collections.newSetFromMap(new IdentityHashMap<>());

    public QuantityMappings(List<SourceFile> files) {
        this.classes = ProjectClasses.of(files);
        for (SourceFile file : files) {
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (call.getNameAsString().equals("setAmount") && call.getArguments().size() == 1
                        && call.getArgument(0) instanceof MethodCallExpr get && get.getNameAsString().equals("getAmount")
                        && get.getArguments().isEmpty() && get.getScope().isPresent()) {
                    record(call, get.getScope().get());
                }
            }
        }
        quantities.removeAll(ambiguous);
    }

    public boolean isQuantity(VariableDeclarator member) {
        return member.getNameAsString().equals("amount") && member.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(quantities::contains).isPresent();
    }

    private void record(MethodCallExpr call, Expression input) {
        ClassOrInterfaceDeclaration from = owner(input).orElse(null);
        if (from == null) {
            return;
        }
        ClassOrInterfaceDeclaration to = destination(call).orElse(null);
        if (to != null && to.getFieldByName("price").isPresent() && to.getFieldByName("totalPrice").isPresent()
                && to.getFieldByName("amount").isPresent() && to.getFieldByName("quantity").isEmpty()
                && to.getFieldByName("count").isEmpty()) {
            quantities.add(from);
        } else {
            ambiguous.add(from);
        }
    }

    private Optional<ClassOrInterfaceDeclaration> destination(MethodCallExpr write) {
        Expression receiver = write.getScope().orElse(null);
        while (receiver instanceof MethodCallExpr step && step.getNameAsString().startsWith("set")) {
            receiver = step.getScope().orElse(null);
        }
        if (receiver instanceof ObjectCreationExpr creation) {
            return classes.resolve(creation.getType());
        }
        return receiver == null ? Optional.empty() : declared(receiver);
    }

    private Optional<ClassOrInterfaceDeclaration> owner(Expression value) {
        Optional<ClassOrInterfaceDeclaration> direct = declared(value);
        if (direct.isPresent() || !(LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter element)
                || !(element.getParentNode().orElse(null) instanceof LambdaExpr lambda)
                || !(lambda.getParentNode().orElse(null) instanceof MethodCallExpr map)
                || !map.getNameAsString().equals("map") || !(map.getScope().orElse(null) instanceof MethodCallExpr stream)
                || !stream.getNameAsString().equals("stream")
                || !(stream.getScope().orElse(null) instanceof MethodCallExpr getter) || getter.getScope().isEmpty()) {
            return direct;
        }
        String property = PropertyAccess.readProperty(getter).orElse(null);
        if (property == null) {
            return Optional.empty();
        }
        return declared(getter.getScope().get()).flatMap(type -> type.getFieldByName(property)).stream()
                .flatMap(field -> field.getVariables().stream())
                .filter(member -> member.getNameAsString().equals(property))
                .flatMap(member -> LibraryTypes.argument(member.getType(), 0).stream())
                .filter(Type::isClassOrInterfaceType)
                .flatMap(type -> classes.resolve(type.asClassOrInterfaceType()).stream()).findFirst();
    }

    private Optional<ClassOrInterfaceDeclaration> declared(Expression value) {
        return LibraryTypes.declared(value).filter(Type::isClassOrInterfaceType)
                .flatMap(type -> classes.resolve(type.asClassOrInterfaceType()));
    }
}
