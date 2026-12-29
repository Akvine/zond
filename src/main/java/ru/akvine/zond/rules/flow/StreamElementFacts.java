package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.DeclaredMembers;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Факты относятся только к текущей лямбде. У элементов разных групп условия противоположны. */
public final class StreamElementFacts {
    public static void refine(LambdaExpr lambda, FlowState state) {
        StreamSelection selection = StreamSelection.before(lambda);
        if (selection == null) {
            return;
        }
        String parameter = lambda.getParameter(0).getNameAsString();
        Map<String, ElementNullTest> tests = new LinkedHashMap<>();
        for (StreamSelection.Condition condition : selection.conditions()) {
            for (ElementNullTest test : ElementNullTest.from(condition)) {
                ElementNullTest existing = tests.putIfAbsent(test.key(parameter), test);
                if (existing != null && existing.isNull() != test.isNull()) {
                    // Противоречащие фильтры не оставляют элементов для обработки.
                    return;
                }
            }
        }
        ElementNullTest item = tests.remove(parameter);
        if (item != null) {
            if (selection.excludesNull() && item.isNull()) {
                return;
            }
            FlowValue value = state.get(parameter);
            if (value != null && (value.isNotNull() && item.isNull() || value.isNull() && !item.isNull())) {
                return;
            }
            if (value == null || !value.isNotNull() && !value.isNull()) {
                state.assign(parameter, fact(item));
            }
        }
        tests.forEach((key, test) -> {
            FlowValue value = memberValue(selection.element(), test);
            if (value != null) {
                state.rememberRead(key, value, Set.of(parameter));
            }
        });
    }

    public static FlowValue memberValue(Type element, ElementNullTest test) {
        if (element == null || !element.isClassOrInterfaceType()) {
            return null;
        }
        String name = element.asClassOrInterfaceType().getNameWithScope();
        TypeDeclaration<?> owner = ProjectDeclarations.of(element).find(name, element).orElse(null);
        if (owner == null) {
            return null;
        }
        String field = test.member();
        MethodDeclaration getter = null;
        if (test.getter()) {
            for (MethodDeclaration candidate : DeclaredMembers.of(owner).methods(field)) {
                if (candidate.getParameters().isEmpty()) {
                    if (getter != null) {
                        return null;
                    }
                    getter = candidate;
                }
            }
            if (getter == null && owner instanceof RecordDeclaration record) {
                return component(record, field) ? fact(test) : null;
            }
            field = FlowAccessPaths.returnedField(getter);
            if (field == null) {
                return null;
            }
        }
        if (owner instanceof RecordDeclaration record) {
            return component(record, field) ? fact(test) : null;
        }
        FieldDeclaration declaration = FlowFields.declaration(owner, field).orElse(null);
        if (declaration == null || declaration.isStatic()) {
            return null;
        }
        if (declaration.isVolatile()) {
            return new VolatileRead(declaration, field, getter).nextRead(test.check());
        }
        boolean fixed = getter == null || getter.isFinal() || getter.isPrivate()
                || owner.isClassOrInterfaceDeclaration() && owner.asClassOrInterfaceDeclaration().isFinal();
        return fixed && declaration.isFinal() ? fact(test) : null;
    }

    public static boolean component(RecordDeclaration record, String field) {
        return record.getParameters().stream().anyMatch(component -> component.getNameAsString().equals(field));
    }

    public static FlowValue fact(ElementNullTest test) {
        return test.isNull() ? FlowValue.nullValue("по условию отбора здесь остаются только null", test.check())
                : FlowValue.notNull("по условию отбора здесь исключён null", test.check());
    }
}
