package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstructorFields;
import ru.akvine.zond.rules.support.ConstructorSelection;
import ru.akvine.zond.rules.support.PersistenceAccessors;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Связывает аргументы конструктора с их параметрами и с фактически заполненными полями. */
public final class ConstructorInputs {
    private final ConstructorFields fields = new ConstructorFields(new PersistenceAccessors());

    private final Map<ConstructorDeclaration, List<ObjectCreationExpr>> calls = new IdentityHashMap<>();

    public void visit(ObjectCreationExpr creation, BiConsumer<Node, Expression> consumer) {
        List<Expression> arguments = creation.getArguments();
        if (arguments.isEmpty()) {
            return;
        }
        TypeDeclaration<?> type = DiagnosticMethods.owner(creation).orElse(null);
        if (type == null) {
            return;
        }
        ConstructorDeclaration selected = ConstructorSelection.choose(type.getConstructors(), arguments).orElse(null);
        if (selected != null && selected.getParameters().size() == arguments.size()) {
            calls.computeIfAbsent(selected, ignored -> new ArrayList<>()).add(creation);
        }
        Map<String, Integer> positions = fields.of(creation, type);
        if (positions.isEmpty()) {
            return;
        }
        if (type instanceof RecordDeclaration record) {
            for (Parameter component : record.getParameters()) {
                accept(positions.get(component.getNameAsString()), component, arguments, consumer);
            }
        }
        for (FieldDeclaration field : type.getFields()) {
            if (field.isStatic()) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                accept(positions.get(variable.getNameAsString()), variable, arguments, consumer);
            }
        }
    }

    public List<ObjectCreationExpr> callsTo(ConstructorDeclaration target) {
        return calls.getOrDefault(target, List.of());
    }

    /** Если у конструктора и поля совпадают имена, источником служит реальная запись поля. */
    public static boolean mirrorsField(Parameter parameter) {
        if (!(parameter.getParentNode().orElse(null) instanceof ConstructorDeclaration constructor)
                || !(constructor.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return false;
        }
        String name = parameter.getNameAsString();
        return owner.getFieldByName(name).filter(field -> !field.isStatic()).isPresent()
                || owner instanceof RecordDeclaration record && record.getParameters().stream()
                .anyMatch(component -> component.getNameAsString().equals(name));
    }

    public static void accept(Integer position, Node member, List<Expression> arguments,
                              BiConsumer<Node, Expression> consumer) {
        if (position != null && position >= 0 && position < arguments.size()) {
            consumer.accept(member, arguments.get(position));
        }
    }
}
