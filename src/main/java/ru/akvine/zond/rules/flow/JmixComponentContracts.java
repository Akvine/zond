package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.JmixScreenDescriptors;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Optional;
import java.util.Set;

/** Применяет контракт компонента только при однозначной связи контроллера с XML. */
public final class JmixComponentContracts {
    private static final Set<String> GETTERS = Set.of(
            "getColumn", "getTab", "getHeaderRow", "getDefaultHeaderRow", "getCell", "getLoader",
            "getValue", "getSingleSelected");
    private static final Set<String> CHANGES = Set.of(
            "removeColumn", "removeAllColumns", "setColumns", "removeHeaderRow", "setDefaultHeaderRow");
    private static final Set<String> INJECTION = Set.of("Autowired", "Inject");
    private static final String GRID = "dataGrid";
    private static final String HEADER = "getHeaderRow";
    private static final String DEFAULT_HEADER = "getDefaultHeaderRow";

    private JmixComponentContracts() {
    }

    public static boolean nonNull(MethodCallExpr getter) {
        String name = getter.getNameAsString();
        if (!GETTERS.contains(name) || getter.getScope().isEmpty()) {
            return false;
        }
        JmixScreenDescriptors screen = JmixScreenDescriptors.of(getter).orElse(null);
        if (screen == null) {
            return false;
        }
        try {
            if (!jmixMethod(getter)) {
                return false;
            }
            return switch (name) {
                case "getTab" -> tab(screen, getter);
                case "getColumn" -> column(screen, getter);
                case HEADER, DEFAULT_HEADER -> header(screen, getter).isPresent();
                case "getCell" -> cell(screen, getter);
                case "getLoader" -> collectionLoader(screen, getter);
                case "getValue" -> JmixFieldValues.nonNull(screen, getter);
                case "getSingleSelected" -> JmixSelections.nonNull(screen, getter);
                default -> false;
            };
        } catch (RuntimeException | StackOverflowError unresolved) {
            return false;
        }
    }

    public static boolean jmixMethod(MethodCallExpr getter) {
        return Types.bytecodeMethod(getter).map(method -> method.declaringType().getQualifiedName())
                .filter(name -> name.startsWith("io.jmix.ui.")).isPresent();
    }

    public static VariableDeclarator injected(Expression scope) {
        Expression receiver = Nodes.unwrap(scope);
        if (receiver instanceof CastExpr cast) {
            receiver = Nodes.unwrap(cast.getExpression());
        }
        if (!(LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !field.isPrivate() || field.isStatic() || variable.getInitializer().isPresent()
                || !Annotations.hasAny(field, INJECTION)
                || ControllerUses.of(variable).assigned(variable.getNameAsString())) {
            return null;
        }
        return variable;
    }

    public static String argument(MethodCallExpr call) {
        return call.getArguments().size() == 1 ? string(call.getArgument(0)) : "";
    }

    public static String string(Expression value) {
        return ConstantValues.evaluate(value).filter(String.class::isInstance).map(String.class::cast).orElse("");
    }

    public static String annotationValue(Node node, String name, String attribute) {
        if (!(node instanceof NodeWithAnnotations<?> annotated)) {
            return "";
        }
        AnnotationExpr annotation = Annotations.find(annotated, name).orElse(null);
        if (annotation == null) {
            return "";
        }
        if (annotation.isSingleMemberAnnotationExpr() && attribute.equals("value")) {
            return string(annotation.asSingleMemberAnnotationExpr().getMemberValue());
        }
        if (!annotation.isNormalAnnotationExpr()) {
            return "";
        }
        return annotation.asNormalAnnotationExpr().getPairs().stream()
                .filter(pair -> pair.getNameAsString().equals(attribute))
                .map(pair -> string(pair.getValue())).findFirst().orElse("");
    }

    private static boolean tab(JmixScreenDescriptors screen, MethodCallExpr call) {
        VariableDeclarator field = injected(call.getScope().orElseThrow());
        String id = argument(call);
        return field != null && !id.isBlank() && unchanged(field, Set.of("removeTab", "removeAllTabs"))
                && screen.component(field.getNameAsString(), "tabSheet").stream()
                        .flatMap(sheet -> sheet.children("tab").stream())
                        .anyMatch(tab -> tab.attribute("id").equals(id));
    }

    private static boolean column(JmixScreenDescriptors screen, MethodCallExpr call) {
        VariableDeclarator field = injected(call.getScope().orElseThrow());
        if (field == null || call.getArguments().size() != 1) {
            return false;
        }
        XmlElement grid = screen.component(field.getNameAsString(), GRID).orElse(null);
        return grid != null && (addedImmediatelyBefore(field, call)
                || hasColumn(grid, argument(call)) && unchanged(field, CHANGES));
    }

    private static boolean addedImmediatelyBefore(VariableDeclarator field, MethodCallExpr call) {
        Statement statement = call.findAncestor(Statement.class).orElse(null);
        if (statement == null || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)
                || Nodes.isInNestedScope(call, statement)
                || !(call.getArgument(0) instanceof NameExpr name)
                || !LocalTypes.isLocal(name, name.getNameAsString())) {
            return false;
        }
        Statement previous = null;
        for (Statement current : block.getStatements()) {
            if (current == statement) {
                break;
            }
            previous = current;
        }
        return previous != null && previous.isExpressionStmt()
                && previous.asExpressionStmt().getExpression() instanceof MethodCallExpr add
                && add.getNameAsString().equals("addColumn") && !add.getArguments().isEmpty()
                && add.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == field
                && add.getArgument(0) instanceof NameExpr key && key.getNameAsString().equals(name.getNameAsString())
                && add.findFirst(AssignExpr.class).isEmpty()
                && statement.findFirst(AssignExpr.class).isEmpty();
    }

    private static boolean hasColumn(XmlElement grid, String id) {
        return !id.isBlank() && grid.child("columns").stream()
                .flatMap(columns -> columns.children("column").stream())
                .anyMatch(column -> id.equals(column.attribute("id")));
    }

    private static boolean cell(JmixScreenDescriptors screen, MethodCallExpr call) {
        return call.getScope().orElse(null) instanceof MethodCallExpr row
                && (row.getNameAsString().equals(HEADER) || row.getNameAsString().equals(DEFAULT_HEADER))
                && header(screen, row).filter(grid -> hasColumn(grid, argument(call))).isPresent();
    }

    private static Optional<XmlElement> header(JmixScreenDescriptors screen, MethodCallExpr call) {
        if (call.getNameAsString().equals(HEADER)) {
            if (call.getArguments().size() != 1
                    || ConstantValues.evaluate(call.getArgument(0)).filter(Long.valueOf(0)::equals).isEmpty()) {
                return Optional.empty();
            }
        } else if (!call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        VariableDeclarator field = call.getScope().map(JmixComponentContracts::injected).orElse(null);
        if (field == null || !unchanged(field, CHANGES)) {
            return Optional.empty();
        }
        return screen.component(field.getNameAsString(), GRID)
                .filter(grid -> !"false".equalsIgnoreCase(grid.attribute("headerVisible")));
    }

    private static boolean collectionLoader(JmixScreenDescriptors screen, MethodCallExpr getter) {
        VariableDeclarator field = injected(getter.getScope().orElseThrow());
        MethodDeclaration method = getter.findAncestor(MethodDeclaration.class).orElse(null);
        String loader = annotationValue(method, "Install", "to");
        return field != null && !loader.isEmpty() && unchanged(field, Set.of("setLoader"))
                && screen.component(field.getNameAsString(), "collection")
                        .flatMap(collection -> collection.child("loader"))
                        .filter(element -> element.attribute("id").equals(loader)).isPresent();
    }

    public static boolean unchanged(VariableDeclarator field, Set<String> mutations) {
        ControllerUses uses = ControllerUses.of(field);
        for (String mutation : mutations) {
            if (uses.referenced(mutation)) {
                return false;
            }
            for (MethodCallExpr call : uses.calls(mutation)) {
                if (call.getScope().map(JmixComponentContracts::injected).orElse(null) == field) {
                    return false;
                }
            }
        }
        return true;
    }
}
