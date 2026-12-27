package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Уточнения для Jmix Classic UI. Вне конкретной точки передачи управления применяем обычный @Nullable из JAR.
 */
public final class JmixCallbackContracts {
    private static final String SCREEN = "io.jmix.ui.screen.";
    private static final String CONTEXT = "io.jmix.core.LoadContext";
    private static final String LOADER = "io.jmix.ui.model.CollectionLoader";
    private static final String ACTION = "io.jmix.ui.component.inputdialog.InputDialogAction";
    private static final String EVENT = ACTION + ".InputDialogActionPerformed";

    private JmixCallbackContracts() {}

    public static boolean nonNullResult(MethodCallExpr getter) {
        if (getter.getNameAsString().equals("getOldValue")) {
            return JmixEntityChanges.hasRequiredOriginal(getter);
        }
        if (JmixComponentContracts.nonNull(getter)) {
            return true;
        }
        String name = getter.getNameAsString();
        if (!(name.equals("getQuery") || name.equals("getInputDialog")) || !getter.getArguments().isEmpty()
                || !(getter.getScope().orElse(null) instanceof NameExpr receiver)) {
            return false;
        }
        try {
            if (name.equals("getQuery")) {
                return declaredBy(getter, CONTEXT) && fromCallback(receiver, CONTEXT, true);
            }
            return declaredBy(getter, EVENT) && fromCallback(receiver, EVENT, true);
        } catch (RuntimeException | StackOverflowError unresolved) {
            // Например, отсутствует транзитивная зависимость, необходимая для разрешения типа загрузчика.
            return false;
        }
    }

    private static boolean fromCallback(NameExpr usage, String type, boolean followCaller) {
        Node declaration = LocalTypes.findDeclaration(usage).orElse(null);
        if (type.equals(CONTEXT) && declaration instanceof VariableDeclarator local) {
            return local.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                    && local.getInitializer().orElse(null) instanceof MethodCallExpr factory
                    && factory.getNameAsString().equals("createLoadContext") && factory.getArguments().isEmpty()
                    && declaredBy(factory, LOADER)
                    && factory.getScope().flatMap(LocalTypes::findDeclaration)
                            .filter(VariableDeclarator.class::isInstance).map(VariableDeclarator.class::cast)
                            .filter(JmixCallbackContracts::collectionLoader).isPresent()
                    && unchanged(usage, local, true);
        }
        if (!(declaration instanceof Parameter parameter) || !unchanged(usage, parameter, type.equals(CONTEXT))) {
            return false;
        }
        Node parent = parameter.getParentNode().orElse(null);
        if (parent instanceof LambdaExpr lambda) {
            return type.equals(EVENT) && validatedAction(lambda);
        }
        if (!(parent instanceof MethodDeclaration method) || !method.isPrivate() || !exact(parameter.getType(), type)) {
            return false;
        }
        if (!method.getAnnotations().isEmpty()) {
            return type.equals(CONTEXT) && loadDelegate(method);
        }
        // На один уровень передаём контракт в закрытый вспомогательный метод. Достаточно одного другого
        // источника аргумента, чтобы гарантии обработчика уже нельзя было распространить на этот метод.
        int index = method.getParameters().indexOf(parameter);
        return followCaller && ControllerUses.of(method).allCallers(method,
                call -> call.getArgument(index) instanceof NameExpr argument && fromCallback(argument, type, false));
    }

    private static boolean unchanged(NameExpr usage, Node declaration, boolean context) {
        Node body = Nodes.enclosingCallable(usage).orElse(null);
        if (body == null) {
            return false;
        }
        return body.findFirst(NameExpr.class, other -> {
            if (other == usage || !other.getNameAsString().equals(usage.getNameAsString())
                    || LocalTypes.findDeclaration(other).orElse(null) != declaration) {
                return false;
            }
            Node parent = other.getParentNode().orElse(null);
            if (!context) {
                // У события нет сеттера диалога, но сам параметр может получить другое значение.
                return parent instanceof AssignExpr assignment && assignment.getTarget() == other;
            }
            // LoadContext изменяем. Передача наружу, вторая ссылка и setQuery(null) снимают гарантию.
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != other) {
                return true;
            }
            return switch (call.getNameAsString()) {
                case "getQuery", "getFetchPlan" -> !call.getArguments().isEmpty();
                case "setJoinTransaction" -> !(call.getParentNode().orElse(null) instanceof ExpressionStmt);
                default -> true;
            };
        }).isEmpty();
    }

    // CollectionLoaderImpl.createLoadContext() создаёт запрос через setQueryString() до вызова loadDelegate.
    // У InstanceLoader, у произвольного LoadContext и у других точек расширения такой гарантии нет.
    private static boolean loadDelegate(MethodDeclaration method) {
        AnnotationExpr install = annotation(method, SCREEN + "Install").orElse(null);
        if (install == null || !install.isNormalAnnotationExpr() || method.getParameters().size() != 1
                || !exact(method.getType(), "java.util.List") || method.getAnnotations().size() != 1) {
            return false;
        }
        String id = "";
        boolean loader = false;
        for (MemberValuePair pair : install.asNormalAnnotationExpr().getPairs()) {
            Expression value = pair.getValue();
            switch (pair.getNameAsString()) {
                case "to" -> id = value.isStringLiteralExpr() ? value.asStringLiteralExpr().asString() : "";
                case "target" -> loader = value instanceof FieldAccessExpr target
                        && target.getNameAsString().equals("DATA_LOADER")
                        && target.getScope() instanceof NameExpr owner
                        && Types.resolveTypeName(owner).filter(type -> exact(type, SCREEN + "Target")).isPresent();
                case "subject" -> {
                    if (!value.isStringLiteralExpr()
                            || !value.asStringLiteralExpr().asString().equals("loadDelegate")) {
                        return false;
                    }
                }
                default -> {
                    return false;
                }
            }
        }
        return loader && !id.isBlank()
                && LocalTypes.findField(method, id).filter(JmixCallbackContracts::collectionLoader).isPresent()
                && ControllerUses.of(method).noDirectCalls(method);
    }

    private static boolean collectionLoader(VariableDeclarator loader) {
        if (!(loader.getParentNode().orElse(null) instanceof FieldDeclaration field) || !field.isPrivate()
                || loader.getInitializer().isPresent() || !exact(loader.getType(), LOADER)
                || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> controller)
                || annotation(controller, SCREEN + "UiController").isEmpty()
                || (annotation(field, "org.springframework.beans.factory.annotation.Autowired").isEmpty()
                        && annotation(field, "javax.inject.Inject").isEmpty())) {
            return false;
        }
        // PreLoadEvent предоставляет изменяемый контекст до вызова делегата.
        return ControllerUses.of(controller).unchangedLoader(loader.getNameAsString());
    }

    // InputDialogAction.actionPerform() публикует событие только для ненулевого валидного диалога,
    // если validationRequired остался true. Конфигурация после withHandler тоже влияет на это условие.
    private static boolean validatedAction(LambdaExpr lambda) {
        if (!(lambda.getParentNode().orElse(null) instanceof MethodCallExpr handler)
                || !handler.getNameAsString().equals("withHandler") || !declaredBy(handler, ACTION)) {
            return false;
        }
        Node end = Nodes.outerCall(handler);
        if (!installedAction(end) && !returnedAction(end)) {
            return false;
        }
        Node cursor = end;
        while (cursor instanceof MethodCallExpr call) {
            switch (call.getNameAsString()) {
                case "action" -> {
                    return declaredBy(call, ACTION);
                }
                case "withValidationRequired" -> {
                    if (call.getArguments().size() != 1 || !call.getArgument(0).isBooleanLiteralExpr()
                            || !call.getArgument(0).asBooleanLiteralExpr().getValue()) {
                        return false;
                    }
                }
                case "withCaption", "withDescription", "withIcon", "withShortcut", "withPrimary", "withHandler" -> {}
                default -> {
                    return false;
                }
            }
            cursor = call.getScope().orElse(null);
        }
        return cursor instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()
                && exact(creation.getType(), ACTION);
    }

    private static boolean installedAction(Node action) {
        return action.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getNameAsString().equals("withActions") && call.getScope().orElse(null) != action
                && declaredBy(call, "io.jmix.ui.Dialogs.InputDialogBuilder");
    }

    private static boolean returnedAction(Node action) {
        return action.getParentNode().orElse(null) instanceof ReturnStmt result
                && Nodes.enclosingCallable(result).orElse(null) instanceof MethodDeclaration factory
                && !Nodes.isInNestedScope(result, factory) && factory.isPrivate() && factory.getAnnotations().isEmpty()
                && exact(factory.getType(), ACTION)
                && ControllerUses.of(factory).allCallers(factory, JmixCallbackContracts::installedAction);
    }

    /**
     * Учитываем и обращения из вложенных классов. Обходим файл один раз при первом подходящем
     * контракте Jmix, даже если его повторно проверяют на нескольких путях и в разных методах.
     */
    public static final class ControllerUses {
        private static final DataKey<ControllerUses> KEY = new DataKey<>() {};
        private final CompilationUnit unit;
        private final Set<String> references = new HashSet<>();
        private final Set<String> assignments = new HashSet<>();
        private final Map<String, List<MethodCallExpr>> calls = new HashMap<>();
        private boolean preLoadEvent;

        private ControllerUses(CompilationUnit unit) {
            this.unit = unit;
            unit.walk(this::record);
        }

        public static ControllerUses of(Node node) {
            CompilationUnit unit = node.findCompilationUnit().orElseThrow();
            SimpleName key = unit.getType(0).getName();
            synchronized (key) {
                ControllerUses index = key.findData(KEY).orElse(null);
                if (index == null || index.unit != unit) {
                    index = new ControllerUses(unit);
                    key.setData(KEY, index);
                }
                return index;
            }
        }

        private void record(Node node) {
            if (node instanceof MethodCallExpr call) {
                calls.computeIfAbsent(call.getNameAsString(), ignored -> new ArrayList<>(1)).add(call);
            } else if (node instanceof MethodReferenceExpr reference) {
                references.add(reference.getIdentifier());
            } else if (node instanceof ClassOrInterfaceType type && type.getNameAsString().equals("PreLoadEvent")) {
                preLoadEvent = true;
            } else if (node instanceof AssignExpr assignment) {
                Expression target = Nodes.unwrap(assignment.getTarget());
                if (target instanceof NameExpr name) {
                    assignments.add(name.getNameAsString());
                } else if (target instanceof FieldAccessExpr access) {
                    assignments.add(access.getNameAsString());
                }
            }
        }

        public boolean assigned(String name) {
            return assignments.contains(name);
        }

        public List<MethodCallExpr> calls(String name) {
            return calls.getOrDefault(name, List.of());
        }

        public boolean referenced(String name) {
            return references.contains(name);
        }

        private boolean unchangedLoader(String name) {
            return !preLoadEvent && !assignments.contains(name) && !calls.containsKey("addPreLoadListener")
                    && !calls.containsKey("getLoadDelegate");
        }

        public boolean noDirectCalls(MethodDeclaration method) {
            String name = method.getNameAsString();
            return !references.contains(name) && !calls.containsKey(name);
        }

        public boolean allCallers(MethodDeclaration method, Predicate<MethodCallExpr> accepted) {
            String name = method.getNameAsString();
            if (references.contains(name) || method.getParameters().stream().anyMatch(Parameter::isVarArgs)) {
                return false;
            }
            boolean found = false;
            for (MethodCallExpr call : calls.getOrDefault(name, List.of())) {
                if (call.getArguments().size() == method.getParameters().size()) {
                    if (!accepted.test(call)) {
                        return false;
                    }
                    found = true;
                }
            }
            return found;
        }
    }

    public static boolean actionHandler(MethodDeclaration method) {
        return method.getParameters().size() == 1
                && exact(method.getParameter(0).getType(), "io.jmix.ui.action.Action.ActionPerformedEvent")
                && componentBinding(method, "Subscribe") && ControllerUses.of(method).noDirectCalls(method);
    }

    public static boolean componentBinding(MethodDeclaration method, String name) {
        AnnotationExpr binding = annotation(method, SCREEN + name).orElse(null);
        if (binding == null || !binding.isNormalAnnotationExpr()) {
            return binding != null;
        }
        for (MemberValuePair pair : binding.asNormalAnnotationExpr().getPairs()) {
            Expression value = pair.getValue();
            if (pair.getNameAsString().equals("target")) {
                if (!(value instanceof FieldAccessExpr target) || !target.getNameAsString().equals("COMPONENT")
                        || !(target.getScope() instanceof NameExpr owner)
                        || Types.resolveTypeName(owner).filter(type -> exact(type, SCREEN + "Target")).isEmpty()) {
                    return false;
                }
            } else if (pair.getNameAsString().equals("required")) {
                if (!value.isBooleanLiteralExpr() || !value.asBooleanLiteralExpr().getValue()) {
                    return false;
                }
            } else if (pair.getNameAsString().equals("type")) {
                return false;
            }
        }
        return true;
    }

    private static Optional<AnnotationExpr> annotation(NodeWithAnnotations<?> node, String name) {
        return Annotations.find(node, name.substring(name.lastIndexOf('.') + 1))
                .filter(annotation -> annotation.findCompilationUnit()
                        .flatMap(unit -> Types.solveTypeName(unit, annotation.getNameAsString()))
                        .filter(type -> exact(type, name)).isPresent());
    }

    private static boolean declaredBy(MethodCallExpr call, String owner) {
        return Types.bytecodeMethod(call).orElse(null) instanceof JavassistMethodDeclaration target
                && target.declaringType().getQualifiedName().replace('$', '.').equals(owner);
    }

    private static boolean exact(Type type, String name) {
        return Types.resolve(type).filter(resolved -> exact(resolved, name)).isPresent();
    }

    private static boolean exact(ResolvedType type, String name) {
        return type.isReferenceType() && type.asReferenceType().getQualifiedName().replace('$', '.').equals(name);
    }
}
