package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;

import java.util.Set;
import java.util.regex.Pattern;

/** Ограничение относится к конкретному вызову. Один Pageable бывает и ограниченным, и unpaged(). */
public enum QueryWindow {
    ALL, MATCHING, POSSIBLE, RESTRICTED;

    private static final String DOMAIN = "org.springframework.data.domain.";
    private static final Set<String> PAGE = Set.of("Pageable", "PageRequest", "QPageRequest", "Limit",
            "Window", "ScrollPosition", "OffsetScrollPosition", "KeysetScrollPosition");
    private static final Set<String> SORT = Set.of("Sort", "QSort", "JpaSort");
    private static final Set<String> SINGLE = Set.of("findById", "getById", "findOne", "getOne", "findAllById",
            "findByIdIn", "findAllByIdIn", "findByIds", "getReferenceById");
    private static final Pattern HEAD = Pattern.compile(
            "^(?:find|read|get|query|search)(?:Distinct)?(?:Top|First)\\d*(?:Distinct)?(?:By.*)?$");
    private static final Pattern PAGE_METHOD = Pattern.compile(".*(?:Page|Paged|Pageable|Pagination|Slice|WithLimit)(?:By.*)?$");

    public static QueryWindow of(MethodCallExpr query, MethodDeclaration method) {
        String name = query.getNameAsString();
        if (SINGLE.contains(name) || HEAD.matcher(name).matches()) {
            return RESTRICTED;
        }
        String sql = method == null ? "" : Queries.find(method).flatMap(Queries::text).orElse("");
        QueryWindow volume = sql.isBlank() ? null : SelectionVolume.sql(SqlTokens.parse(sql));
        if (volume == RESTRICTED) {
            return RESTRICTED;
        }
        boolean all = name.equals("findAll") && sql.isBlank();
        boolean unpaged = false;
        for (int i = 0; i < query.getArguments().size(); i++) {
            Argument kind = argument(query.getArgument(i), method, i);
            if (kind == Argument.BOUNDED) {
                return RESTRICTED;
            }
            all &= kind == Argument.ORDER || kind == Argument.UNBOUNDED;
            unpaged |= kind == Argument.UNBOUNDED;
        }
        int condition = name.indexOf("By");
        String subject = condition < 0 ? name : name.substring(0, condition);
        if (!unpaged && (PAGE_METHOD.matcher(subject).matches()
                || method != null && pageResult(method.getType()))) {
            return RESTRICTED;
        }
        if (volume != null) {
            return volume;
        }
        return all ? ALL : MATCHING;
    }

    public enum Argument {
        CONDITION, ORDER, BOUNDED, UNBOUNDED
    }

    public static Argument argument(Expression input, MethodDeclaration target, int index) {
        Expression value = LocalTypes.initialExpression(input);
        if (value instanceof MethodCallExpr call) {
            String method = call.getNameAsString();
            if (method.equals("unpaged") && LibrarySymbols.on(call, DOMAIN + "Pageable")
                    || method.equals("unlimited") && LibrarySymbols.on(call, DOMAIN + "Limit")) {
                return Argument.UNBOUNDED;
            }
            if (LibrarySymbols.on(call, DOMAIN + "PageRequest") || LibrarySymbols.on(call, DOMAIN + "Pageable")
                    || LibrarySymbols.on(call, DOMAIN + "Limit")) {
                return Argument.BOUNDED;
            }
            if (LibrarySymbols.on(call, DOMAIN + "Sort")) {
                return Argument.ORDER;
            }
        }
        String type = LibraryTypes.declared(input).map(RepositoryPagination::special).orElse("");
        if (type.isEmpty() && target != null && index < target.getParameters().size()) {
            type = RepositoryPagination.special(target.getParameter(index).getType());
        }
        if (type.isEmpty() && value instanceof MethodCallExpr call) {
            type = Types.declaration(call).map(method -> RepositoryPagination.special(method.getType())).orElse("");
        }
        if (PAGE.contains(type)) {
            return Argument.BOUNDED;
        }
        if (SORT.contains(type)) {
            return Argument.ORDER;
        }
        // Код с недоступной сигнатурой. Не ищем подстроку в значениях аргументов или названиях полей.
        if (value.isNameExpr() && LocalTypes.findDeclaration(value).isEmpty()) {
            String name = value.asNameExpr().getNameAsString();
            if (Set.of("page", "pageable", "pageRequest", "limit", "pageSize").contains(name)) {
                return Argument.BOUNDED;
            }
            if (name.equals("sort")) {
                return Argument.ORDER;
            }
        }
        return Argument.CONDITION;
    }

    public static boolean pageResult(Type type) {
        String name = LocalTypes.typeName(type);
        return (name.equals("Page") || name.equals("Slice") || name.equals("Window"))
                && LibraryTypes.compatible(type, DOMAIN + name);
    }

    /** Учитывается уровень внешнего запроса. Вложенный SELECT, имя колонки и комментарий не задают размер выборки. */
    public static boolean restricted(SqlTokens sql) {
        int command = sql.command();
        if (!sql.singleStatement() || !sql.is(command, "select")) {
            return false;
        }
        int head = command + 1;
        if (sql.is(head, "distinct") || sql.is(head, "all")) {
            head++;
        }
        int prefix = head + 1;
        if (sql.is(head, "top") && amount(sql, prefix)) {
            int after = sql.is(prefix, "(") ? sql.close(prefix) + 1 : prefix + 1;
            if (after > 0 && !variableLimit(sql, after) && sql.find(after, 0, "union") < 0) {
                return true;
            }
        }
        int from = sql.find(command + 1, 0, "from");
        for (int i = from + 1; from >= 0 && i < sql.size(); i++) {
            if (sql.depth(i) != 0 || sql.is(i - 1, ".")) {
                continue;
            }
            if (sql.is(i, "limit") && amount(sql, i + 1)) {
                return true;
            }
            if (sql.is(i, "fetch") && (sql.is(i + 1, "first") || sql.is(i + 1, "next"))
                    && (amount(sql, i + 2) || sql.is(i + 2, "row") || sql.is(i + 2, "rows"))) {
                return !variableLimit(sql, i + 2);
            }
        }
        return false;
    }

    /** PERCENT и WITH TIES могут вернуть число строк, пропорциональное размеру входных данных. */
    public static boolean variableLimit(SqlTokens sql, int first) {
        for (int i = first; i < first + 6 && sql.has(i); i++) {
            if (sql.is(i, "percent") || sql.is(i, "with") && sql.is(i + 1, "ties")) {
                return true;
            }
            if (sql.is(i, "from") || sql.is(i, "only")) {
                break;
            }
        }
        return false;
    }

    public static boolean amount(SqlTokens sql, int index) {
        String token = sql.symbol(sql.is(index, "(") ? index + 1 : index);
        return !token.isEmpty() && (Character.isDigit(token.charAt(0)) || token.startsWith(":")
                || token.startsWith("?") || token.startsWith("#{"));
    }
}
