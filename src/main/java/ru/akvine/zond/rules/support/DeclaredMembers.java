package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.SimpleName;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Прямые объявления одного типа. Правила читают неизменяемое дерево, поэтому поиск имени
 * требует одного прохода по членам на весь анализ, даже если такого имени в классе нет.
 * Вложенные типы и предки имеют собственные индексы.
 */
public final class DeclaredMembers {
    private static final DataKey<DeclaredMembers> KEY = new DataKey<>() {
    };

    private final TypeDeclaration<?> owner;
    private final Map<String, VariableDeclarator> fields;
    private final Map<String, EnumConstantDeclaration> constants;
    private final Map<String, List<MethodDeclaration>> methods;

    private DeclaredMembers(TypeDeclaration<?> owner) {
        this.owner = owner;
        if (owner instanceof EnumDeclaration enumeration) {
            constants = new HashMap<>();
            for (EnumConstantDeclaration entry : enumeration.getEntries()) {
                constants.putIfAbsent(entry.getNameAsString(), entry);
            }
        } else {
            constants = Map.of();
        }
        Map<String, VariableDeclarator> variables = new HashMap<>();
        Map<String, List<MethodDeclaration>> overloads = new HashMap<>();
        for (BodyDeclaration<?> member : owner.getMembers()) {
            if (member instanceof FieldDeclaration field) {
                for (VariableDeclarator variable : field.getVariables()) {
                    // При разборе неполного кода одно и то же имя может встретиться дважды.
                    variables.putIfAbsent(variable.getNameAsString(), variable);
                }
            } else if (member instanceof MethodDeclaration method) {
                overloads.computeIfAbsent(method.getNameAsString(), ignored -> new ArrayList<>(1)).add(method);
            }
        }
        overloads.replaceAll((name, declarations) -> List.copyOf(declarations));
        fields = variables.isEmpty() ? Map.of() : variables;
        methods = overloads.isEmpty() ? Map.of() : overloads;
    }

    public static DeclaredMembers of(TypeDeclaration<?> owner) {
        // На самом типе несколько правил хранят данные под разными блокировками.
        // У имени свой контейнер JavaParser, его монитор удерживаем только при обращении к индексу.
        SimpleName key = owner.getName();
        synchronized (key) {
            DeclaredMembers index = key.findData(KEY).orElse(null);
            // JavaParser копирует данные узла при clone(), но объявления нужны из нового дерева.
            if (index == null || index.owner != owner) {
                index = new DeclaredMembers(owner);
                key.setData(KEY, index);
            }
            return index;
        }
    }

    public Optional<EnumConstantDeclaration> constant(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(constants.get(name));
    }

    public Optional<VariableDeclarator> field(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(fields.get(name));
    }

    /** Порядок объявления важен при разрешении перегрузок. Список доступен только для чтения. */
    public List<MethodDeclaration> methods(String name) {
        return name == null ? List.of() : methods.getOrDefault(name, List.of());
    }
}
