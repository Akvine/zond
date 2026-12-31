package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Handlers;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.PropertyProjection;
import ru.akvine.zond.rules.support.RequestBounds;

import java.util.List;

/** Путь к конкретной коллекции DTO запроса, включая вложенные записи и перенос в объект сервиса. */
public final class InListRequest {
    private final PropertyProjection projection;
    private final RequestBounds bounds;

    public InListRequest(ProjectClasses classes) {
        this.projection = new PropertyProjection(classes);
        this.bounds = new RequestBounds(classes, RequestBounds.Quantity.COLLECTION);
    }

    public InListVolume.Origin follow(InListVolume volume, InvocationFrame.Value value, List<String> path) {
        Expression input = value.input();
        CallGraph graph = value.frame().graph();
        if (input instanceof FieldAccessExpr field && !field.getScope().isThisExpr()) {
            return volume.inspect(value.nested(field.getScope()), PropertyProjection.prepend(field.getNameAsString(), path));
        }
        if (input instanceof MethodCallExpr call && call.getScope().isPresent()) {
            if (!path.isEmpty() && PropertyProjection.chain(call)) {
                if (PropertyProjection.setter(call, path.getFirst())) {
                    return volume.inspect(value.nested(call.getArgument(0)), PropertyProjection.tail(path));
                }
                return volume.inspect(value.nested(call.getScope().get()), path);
            }
            if (call.getArguments().isEmpty()) {
                List<MethodDeclaration> targets = graph.targetsOf(call);
                String property = PropertyProjection.getter(call, targets.size() == 1 ? targets.getFirst() : null, graph, 0);
                if (property != null) {
                    InListVolume.Origin origin = volume.inspect(value.nested(call.getScope().get()),
                            PropertyProjection.prepend(property, path));
                    if (origin != null) {
                        return origin;
                    }
                }
            }
        }
        if (input instanceof ObjectCreationExpr object && !path.isEmpty()) {
            PropertyProjection.Component source = projection.component(object, path);
            if (source != null) {
                return volume.inspect(value.nested(source.value()), path.subList(source.consumed(), path.size()));
            }
        }
        if (input.isNameExpr()) {
            if (new InListValidation().guarded(input, path, graph)) {
                return null;
            }
            if (!path.isEmpty()) {
                Node scope = Nodes.enclosingCallable(input).orElse(null);
                for (Expression write : PropertyProjection.writes(input, path.getFirst())) {
                    InListVolume.Origin origin = volume.inspect(value.nested(write), PropertyProjection.tail(path));
                    if (origin != null || scope != null && !Branches.isConditionalWithin(write, scope)) {
                        return origin;
                    }
                }
            }
            if (LocalTypes.findDeclaration(input).orElse(null) instanceof Parameter parameter
                    && parameter.getParentNode().orElse(null) instanceof MethodDeclaration owner) {
                Handlers.Handler handler = Handlers.of(owner, graph.classes()).orElse(null);
                if (handler != null) {
                    return request(handler, parameter, path, value.frame());
                }
            }
        }
        return volume.sources(value, path);
    }

    public InListVolume.Origin request(Handlers.Handler handler, Parameter parameter, List<String> path,
                                       InvocationFrame frame) {
        return switch (bounds.check(handler, parameter, path)) {
            case OPEN -> new InListVolume.Origin(parameter, "приходит из HTTP-запроса, размер задаёт клиент", frame);
            case INACTIVE -> new InListVolume.Origin(parameter,
                    "приходит из HTTP-запроса без каскадной валидации ограничения размера в DTO", frame);
            case UNKNOWN, LIMITED -> null;
        };
    }
}
