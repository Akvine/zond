package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.nodeTypes.NodeWithName;
import com.github.javaparser.ast.observer.AstObserverAdapter;
import com.github.javaparser.ast.observer.ObservableProperty;
import com.github.javaparser.ast.visitor.CloneVisitor;
import com.github.javaparser.ast.visitor.GenericVisitor;

/**
 * JavaParser при каждом поиске типа заново склеивает все части имени пакета и импортов.
 * Готовая строка принадлежит только дереву текущего файла. Квалификаторы остаются
 * отдельными узлами с собственными диапазонами, как у обычного Name.
 */
public final class ImportName extends Name {
    private static final AstObserverAdapter INVALIDATE = new AstObserverAdapter() {
        @Override
        public void propertyChange(Node node, ObservableProperty property, Object previous, Object next) {
            if (property == ObservableProperty.IDENTIFIER || property == ObservableProperty.QUALIFIER) {
                for (Node part = node; part instanceof Name; part = part.getParentNode().orElse(null)) {
                    if (part instanceof ImportName name) {
                        name.qualified = null;
                    }
                }
            }
        }
    };

    private String qualified;

    private ImportName(Name qualifier, String identifier) {
        super(qualifier, identifier);
        qualified = super.asString();
        registerForSubtree(INVALIDATE);
    }

    /** Вызывается после сравнения копий и удаления лексем, до индексации дерева. */
    public static void prepare(CompilationUnit unit) {
        unit.getPackageDeclaration().ifPresent(ImportName::prepareName);
        for (ImportDeclaration declaration : unit.getImports()) {
            prepareName(declaration);
        }
    }

    public static <N extends Node & NodeWithName<N>> void prepareName(N declaration) {
        Name name = declaration.getName();
        if (name.getClass() == Name.class && name.hasQualifier() && name.getTokenRange().isEmpty()
                && name.getComment().isEmpty() && name.getOrphanComments().isEmpty()
                && name.getDataKeys().isEmpty() && declaration.getOrphanComments().isEmpty()) {
            declaration.setName(takeName(name));
        }
    }

    private static ImportName takeName(Name name) {
        Name qualifier = name.getQualifier().orElseThrow();
        name.removeQualifier();
        ImportName result = new ImportName(qualifier, name.getIdentifier());
        name.getRange().ifPresent(result::setRange);
        return result;
    }

    @Override
    public String asString() {
        return qualified != null ? qualified : super.asString();
    }

    // EqualsVisitor JavaParser учитывает фактический класс узла, в том числе у копии дерева.
    @Override
    @SuppressWarnings("unchecked")
    public <R, A> R accept(GenericVisitor<R, A> visitor, A argument) {
        R result = super.accept(visitor, argument);
        if (visitor.getClass() == CloneVisitor.class && result instanceof Name copy && copy.hasQualifier()
                && copy.getComment().isEmpty() && copy.getOrphanComments().isEmpty() && copy.getDataKeys().isEmpty()) {
            return (R) takeName(copy);
        }
        return result;
    }
}
