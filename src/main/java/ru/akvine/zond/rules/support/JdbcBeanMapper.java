package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** BeanPropertyRowMapper в обычном режиме допускает частичное заполнение DTO. */
public record JdbcBeanMapper(String type, Map<String, String> properties, boolean strict, boolean constructible) {
    private static final String MAPPER = "BeanPropertyRowMapper";

    public static Optional<JdbcBeanMapper> of(Expression value, Expression argument) {
        ClassExpr target = null;
        boolean strict = false;
        if (value instanceof ObjectCreationExpr object && object.getType().getNameAsString().equals(MAPPER)
                && object.getAnonymousClassBody().isEmpty()) {
            if (!object.getArguments().isEmpty() && object.getArgument(0) instanceof ClassExpr literal) {
                target = literal;
            }
            strict = object.getArguments().size() == 2 && object.getArgument(1).isBooleanLiteralExpr()
                    && object.getArgument(1).asBooleanLiteralExpr().getValue();
        } else if (value instanceof MethodCallExpr call && call.getNameAsString().equals("newInstance")
                && call.getScope().map(MethodCalls::receiverName).filter(MAPPER::equals).isPresent()
                && !call.getArguments().isEmpty() && call.getArgument(0) instanceof ClassExpr literal) {
            target = literal;
        } else {
            return Optional.empty();
        }
        // Настройки относятся только к этому экземпляру и только к вызовам, следующим за ними.
        for (MethodCallExpr setting : settings(argument)) {
            Expression option = Nodes.unwrap(setting.getArgument(0));
            boolean definite = !Branches.isConditionalBefore(setting, argument);
            if (setting.getNameAsString().equals("setCheckFullyPopulated")) {
                boolean enabled = option.isBooleanLiteralExpr() && option.asBooleanLiteralExpr().getValue();
                strict = enabled && (definite || strict);
            } else if (setting.getNameAsString().equals("setMappedClass")) {
                target = definite && option instanceof ClassExpr literal ? literal : null;
            }
        }
        if (target == null) {
            return Optional.empty();
        }
        String name = target.getType().asString();
        TypeDeclaration<?> dto = ProjectDeclarations.of(target).find(name, target).orElse(null);
        if (dto == null) {
            return Optional.empty();
        }
        Optional<BeanProperties> bean = BeanProperties.of(dto);
        if (bean.isEmpty()) {
            return Optional.empty();
        }
        boolean constructor = dto.getConstructors().isEmpty()
                || dto.getConstructors().stream().anyMatch(ctor -> ctor.getParameters().isEmpty())
                || Annotations.has(dto, "NoArgsConstructor");
        if (dto instanceof RecordDeclaration record && !record.getParameters().isEmpty()
                && record.getConstructors().isEmpty()) {
            constructor = false;
        }
        return Optional.of(new JdbcBeanMapper(name, bean.get().writable(), strict, constructor));
    }

    private static List<MethodCallExpr> settings(Expression argument) {
        VariableDeclarator mapper = LocalTypes.stableLocal(Nodes.unwrap(argument)).orElse(null);
        if (mapper == null || argument.getBegin().isEmpty()) {
            return List.of();
        }
        BlockStmt block = mapper.findAncestor(BlockStmt.class).orElse(null);
        if (block == null) {
            return List.of();
        }
        return block.findAll(MethodCallExpr.class, call -> call.getArguments().size() == 1
                && (call.getNameAsString().equals("setCheckFullyPopulated")
                        || call.getNameAsString().equals("setMappedClass"))
                && call.getEnd().filter(position -> position.isBefore(argument.getBegin().orElseThrow())).isPresent()
                && call.getScope().map(Nodes::unwrap).flatMap(LocalTypes::findDeclaration).orElse(null) == mapper
                && !Branches.areExclusive(call, argument));
    }

    public void check(MethodCallExpr query, SqlProjection shape, JdbcResults results) {
        if (!constructible) {
            results.report(JdbcResults.Kind.BEAN, query, MAPPER + " создаёт " + type
                    + " без аргументов. Проверьте конструктор или выберите DataClassRowMapper");
            return;
        }
        if (!shape.completeLabels()) {
            return;
        }
        Set<String> missing = new TreeSet<>(properties.keySet());
        boolean matched = false;
        for (SqlProjection.Column column : shape.columns()) {
            for (Map.Entry<String, String> property : properties.entrySet()) {
                String name = property.getKey();
                if (matches(name, column.label())) {
                    missing.remove(name);
                    matched = true;
                    results.conversion(query, column, property.getValue());
                }
            }
        }
        if (strict && !missing.isEmpty()) {
            results.report(JdbcResults.Kind.BEAN, query, "Для " + type + " включён checkFullyPopulated."
                    + " Нет колонок для свойств " + missing);
        } else if (!matched) {
            results.report(JdbcResults.Kind.BEAN, query, "Метки " + shape.labels() + " не соответствуют ни одному"
                    + " записываемому свойству " + type + ". Проверьте set-методы и псевдонимы колонок");
        }
    }

    private boolean matches(String property, String label) {
        String actual = label.replace(" ", "").toLowerCase(Locale.ROOT);
        if (property.equalsIgnoreCase(actual)) {
            return true;
        }
        StringBuilder underscored = new StringBuilder();
        for (int i = 0; i < property.length(); i++) {
            char c = property.charAt(i);
            if (i > 0 && Character.isUpperCase(c)) {
                underscored.append('_');
            }
            underscored.append(Character.toLowerCase(c));
        }
        return actual.contentEquals(underscored);
    }
}
