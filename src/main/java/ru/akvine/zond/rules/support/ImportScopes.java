package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.stmt.LocalClassDeclarationStmt;
import com.github.javaparser.ast.stmt.LocalRecordDeclarationStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.type.TypeParameter;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Локальное имя может закрывать импорт только в своей области видимости. */
public final class ImportScopes {
    private static final Set<String> ENUM = Set.of("Enum");
    private final Map<String, List<Node>> declarations = new HashMap<>();

    public ImportScopes(SourceFile source, Set<String> imports) {
        for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
            if (imports.contains(type.getNameAsString())) {
                declarations.computeIfAbsent(type.getNameAsString(), ignored -> new ArrayList<>()).add(type);
            }
        }
        for (TypeParameter type : source.nodesOf(TypeParameter.class)) {
            if (imports.contains(type.getNameAsString())) {
                declarations.computeIfAbsent(type.getNameAsString(), ignored -> new ArrayList<>()).add(type);
            }
        }
    }

    public boolean hidesType(Node site, String name) {
        for (Node declaration : declarations.getOrDefault(name, List.of())) {
            Node parent = declaration.getParentNode().orElse(null);
            if (parent instanceof LocalClassDeclarationStmt || parent instanceof LocalRecordDeclarationStmt) {
                if (parent.getParentNode().filter(block -> Nodes.isInside(site, block)).isPresent()
                        && declaration.getBegin().isPresent() && site.getBegin().isPresent()
                        && !declaration.getBegin().get().isAfter(site.getBegin().get())) {
                    return true;
                }
            } else if (declaration instanceof TypeParameter && parent instanceof NodeWithTypeParameters<?>
                    && Nodes.isInside(site, parent)) {
                return true;
            } else if (parent instanceof TypeDeclaration<?> owner && inBody(owner, site)) {
                return true;
            }
        }
        return false;
    }

    /** Область видимости члена начинается в теле класса. В аннотациях над классом импорт ещё нужен. */
    public static boolean inBody(TypeDeclaration<?> owner, Node site) {
        for (Node node = site; node != null; node = node.getParentNode().orElse(null)) {
            if (node.getParentNode().orElse(null) == owner) {
                return node instanceof BodyDeclaration<?>;
            }
        }
        return false;
    }

    public static boolean hidesValue(NameExpr name) {
        Node declared = LocalTypes.findDeclaration(name).orElse(null);
        if (declared == null) {
            return false;
        }
        Node parent = declared.getParentNode().orElse(null);
        if (parent instanceof FieldDeclaration field) {
            if (field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner && Nodes.isInside(name, owner)) {
                return inBody(owner, name);
            }
            return name.findAncestor(TypeDeclaration.class).map(type -> inBody(type, name)).orElse(true);
        }
        if (parent instanceof RecordDeclaration record) {
            return inBody(record, name);
        }
        return LocalTypes.nearest(name, List.of(declared)).isPresent();
    }

    public static boolean hidesMethod(MethodCallExpr call) {
        for (Node owner = call.getParentNode().orElse(null); owner != null; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof TypeDeclaration<?> type && inBody(type, call)
                    && !DeclaredMembers.of(type).methods(call.getNameAsString()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Константа enum в метке case доступна без статического импорта. Для int и String это неверно. */
    public static boolean enumLabel(NameExpr name) {
        if (!(name.getParentNode().orElse(null) instanceof SwitchEntry entry)
                || entry.getLabels().stream().noneMatch(label -> label == name)) {
            return false;
        }
        Node owner = entry.getParentNode().orElse(null);
        Expression selector;
        if (owner instanceof SwitchStmt statement) {
            selector = statement.getSelector();
        } else if (owner instanceof SwitchExpr expression) {
            selector = expression.getSelector();
        } else {
            return false;
        }
        String type = LocalTypes.typeOf(selector).orElse("");
        return ProjectDeclarations.of(selector).find(type, selector).filter(TypeDeclaration::isEnumDeclaration).isPresent()
                || Types.isKindOf(selector, ENUM).orElse(false);
    }
}
