package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

/** Позиции аргументов фабрик Spring Data с учётом статического импорта и одноимённых классов. */
public record PageRequestCall(MethodCallExpr site, Expression number, Expression size) {
    private static final String REQUEST = "org.springframework.data.domain.PageRequest";
    private static final String PAGEABLE = "org.springframework.data.domain.Pageable";

    public static PageRequestCall of(MethodCallExpr call) {
        int arity = call.getArguments().size();
        if (call.getNameAsString().equals("of") && arity >= 2 && arity <= 4 && LibrarySymbols.on(call, REQUEST)) {
            return new PageRequestCall(call, call.getArgument(0), call.getArgument(1));
        }
        if (call.getNameAsString().equals("ofSize") && arity == 1
                && (LibrarySymbols.on(call, REQUEST) || LibrarySymbols.on(call, PAGEABLE))) {
            return new PageRequestCall(call, null, call.getArgument(0));
        }
        return null;
    }
}
