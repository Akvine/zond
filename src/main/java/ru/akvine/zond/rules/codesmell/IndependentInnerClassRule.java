package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class IndependentInnerClassRule extends SyntaxRule {
    @Override
    public String code() {
        return RuleCodes.INDEPENDENT_INNER_CLASS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет вложенные классы, которым не нужен экземпляр внешнего класса";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        Set<String> explicitOwners = new HashSet<>();
        for (ObjectCreationExpr creation : sourceFile.nodesOf(ObjectCreationExpr.class)) {
            if (creation.getScope().isPresent()) {
                explicitOwners.add(creation.getType().getNameAsString());
            }
        }
        for (ClassOrInterfaceDeclaration inner : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            if (inner.isInterface() || inner.isStatic() || inner.isAbstract() || !inner.getAnnotations().isEmpty()
                    || !inner.getExtendedTypes().isEmpty() || inner.getMembers().isEmpty()
                    || !(inner.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration enclosing)
                    || enclosing.isInterface() || explicitOwners.contains(inner.getNameAsString())
                    || TestClasses.isInside(inner)) {
                continue;
            }

            Set<String> siblings = innerTypesOf(enclosing);
            if (inner.stream().noneMatch(node -> needsOuterInstance(node, inner, siblings))) {
                violations.add(violation(sourceFile, inner.getName(), "Класс '" + inner.getNameAsString()
                        + "' не обращается к экземпляру внешнего класса. Если способ создания объектов можно менять,"
                        + " рассмотрите static").withConfidence(inner.isPrivate()
                        ? Confidence.PROBABLE : Confidence.SUSPICION));
            }
        }
        return violations;
    }

    // Вызов new Sibling() тоже сохраняет зависимость от внешнего экземпляра.
    public Set<String> innerTypesOf(ClassOrInterfaceDeclaration enclosing) {
        Set<String> names = new HashSet<>();
        for (Node scope = enclosing; scope != null; scope = scope.getParentNode().orElse(null)) {
            if (scope instanceof ClassOrInterfaceDeclaration owner) {
                owner.getMembers().stream().filter(ClassOrInterfaceDeclaration.class::isInstance)
                        .map(ClassOrInterfaceDeclaration.class::cast)
                        .filter(type -> !type.isStatic() && !type.isInterface())
                        .forEach(type -> names.add(type.getNameAsString()));
            }
        }
        return names;
    }

    public boolean needsOuterInstance(Node node, ClassOrInterfaceDeclaration inner, Set<String> siblings) {
        if (node instanceof ThisExpr self && self.getTypeName().isPresent()
                || node instanceof SuperExpr parent && parent.getTypeName().isPresent()) {
            return true;
        }
        if (node instanceof NameExpr name) {
            return !independentName(name, inner);
        }
        if (node instanceof ClassOrInterfaceType type && type.getScope().isEmpty()) {
            return LibraryTypes.parameter(type, type.getNameAsString())
                    .filter(parameter -> !Nodes.isInside(parameter, inner)).isPresent();
        }
        if (node instanceof MethodCallExpr call && call.getScope().isEmpty()) {
            // По имени и арности нельзя исключить перегрузку из внешнего класса.
            return true;
        }
        if (node instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("new")) {
            return true;
        }
        if (node instanceof ObjectCreationExpr creation && creation.getScope().isEmpty()) {
            String name = creation.getType().getNameAsString();
            return !name.equals(inner.getNameAsString()) && siblings.contains(name);
        }
        return false;
    }

    public boolean independentName(NameExpr usage, ClassOrInterfaceDeclaration inner) {
        Node declared = LocalTypes.findDeclaration(usage).orElse(null);
        if (declared != null && Nodes.isInside(declared, inner)) {
            return true;
        }
        // Метод анонимного класса может захватывать локальную переменную охватывающего метода.
        for (Node parent = usage.getParentNode().orElse(null); parent != null && parent != inner;
             parent = parent.getParentNode().orElse(null)) {
            if (parent instanceof ObjectCreationExpr anonymous && anonymous.getAnonymousClassBody().isPresent()
                    && LocalTypes.findDeclaration(anonymous, usage.getNameAsString())
                    .filter(local -> Nodes.isInside(local, inner)).isPresent()) {
                return true;
            }
        }
        return declared != null && declared.getParentNode().orElse(null) instanceof FieldDeclaration field
                && field.isStatic();
    }
}
