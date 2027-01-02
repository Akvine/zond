package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.JacksonProperties;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.Codec;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Представление выбирается для конкретной записи. ObjectWriter.withView возвращает отдельный writer. */
public final class JacksonViews {
    private static final Set<String> FACTORIES = Set.of("writer", "writerWithView", "writerFor",
            "writerWithDefaultPrettyPrinter", "withView", "forType", "with", "without", "withDefaultPrettyPrinter");
    private static final Set<String> TYPES = Set.of("ObjectMapper", "JsonMapper", "ObjectWriter");

    private JacksonViews() {
    }

    public static Optional<RenderFormat> writer(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        TypeDeclaration<?> selected = null;
        boolean bound = false;
        boolean writer = false;
        for (int step = 0; step < 12; step++) {
            String type = current.isObjectCreationExpr() ? current.asObjectCreationExpr().getType().getNameAsString()
                    : LocalTypes.typeOf(current).orElse("");
            if (TYPES.contains(type) && jackson(current, type)) {
                writer = true;
            }
            if (current.isNameExpr() || current.isFieldAccessExpr()) {
                Expression initial = ConstantOperations.stable(current);
                if (initial == null) {
                    break;
                }
                current = Nodes.unwrap(initial);
                continue;
            }
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()
                    || !FACTORIES.contains(call.getNameAsString())) {
                break;
            }
            if (!bound && (call.getNameAsString().equals("writerWithView") || call.getNameAsString().equals("withView"))
                    && call.getArguments().size() == 1) {
                selected = viewType(call.getArgument(0));
                bound = true;
            }
            current = Nodes.unwrap(call.getScope().orElseThrow());
        }
        if (!writer) {
            return Optional.empty();
        }
        return Optional.of(selected == null ? RenderFormat.JACKSON : new RenderFormat(Codec.JACKSON, selected));
    }

    public static boolean jackson(Expression scope, String name) {
        String suffix = "databind." + (name.equals("JsonMapper") ? "json." : "") + name;
        return LibraryTypes.compatible(scope, name, "com.fasterxml.jackson." + suffix)
                || LibraryTypes.compatible(scope, name, "tools.jackson." + suffix);
    }

    public static TypeDeclaration<?> viewType(Expression input) {
        Expression source = ConstantOperations.stableSource(input);
        if (!(source instanceof ClassExpr literal) || !literal.getType().isClassOrInterfaceType()) {
            return null;
        }
        String name = literal.getType().asClassOrInterfaceType().getNameWithScope();
        return ProjectDeclarations.of(literal).find(name, literal).orElse(null);
    }

    /** Неизвестный класс в @JsonView не даёт основания считать поле скрытым. */
    public static boolean visible(TypeDeclaration<?> view, TypeDeclaration<?> owner,
                                  NodeWithAnnotations<?> member, NodeWithAnnotations<?> getter) {
        if (view == null) {
            return true;
        }
        AnnotationExpr annotation = getter == null ? null : JacksonProperties.annotation(getter, "JsonView").orElse(null);
        if (annotation == null) {
            annotation = JacksonProperties.annotation(member, "JsonView")
                    .or(() -> JacksonProperties.annotation(owner, "JsonView")).orElse(null);
        }
        if (annotation == null) {
            return true;
        }
        List<Expression> choices = AnnotationValues.expressions(annotation, Set.of("value"));
        for (Expression choice : choices) {
            TypeDeclaration<?> allowed = viewType(choice);
            if (allowed == null || allowed == view || ProjectDeclarations.of(view).ancestors(view).stream()
                    .anyMatch(ancestor -> ancestor == allowed)) {
                return true;
            }
        }
        return false;
    }
}
