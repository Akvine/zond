package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;

import java.util.Set;
import java.util.function.Predicate;

/** Полная валидация строки ограничивает и каждое непрерывное десятичное поле в ней. */
public final class DecimalSizeChecks {
    private static final Set<String> LINEAR = Set.of("leftPad", "rightPad", "padStart", "padEnd",
            "allocate", "allocateDirect", "ensureCapacity", "nCopies");
    private static final int SMALL_DIGITS = 3;

    private DecimalSizeChecks() {
    }

    public static boolean smallAllocation(Node sink, Expression size) {
        if (!linear(sink) || !(Nodes.unwrap(size) instanceof MethodCallExpr parse) || parse.getArguments().size() != 1
                || !decimalParser(parse)) {
            return false;
        }
        Expression text = Nodes.unwrap(parse.getArgument(0));
        return constrained(text, parse, DecimalSizeChecks::shortDigits, false);
    }

    /** Проверяет целую строку либо конкретную колонку формата вида "код/количество". */
    public static boolean decimalText(Expression text, MethodCallExpr parse, long maximum) {
        Expression value = Nodes.unwrap(text);
        return provenPattern(value, parse, pattern -> fits(pattern, maximum))
                || allColumns(value, maximum);
    }

    /** Проверяет все допустимые форматы аргумента, включая поле проверенной строки после split. */
    public static boolean provenPattern(Expression argument, MethodCallExpr site, Predicate<String> test) {
        return constrained(Nodes.unwrap(argument), site, test, true);
    }

    private static boolean allColumns(Expression value, long maximum) {
        Expression array;
        if (value instanceof ArrayAccessExpr access) {
            array = access.getName();
        } else if (LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator element
                && element.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt loop
                && loop.getVariable().getVariable(0) == element && !ConstantValues.isReassigned(element)) {
            array = loop.getIterable();
        } else {
            return false;
        }
        array = Nodes.unwrap(array);
        if (array.isNameExpr()) {
            VariableDeclarator parts = LocalTypes.stableLocal(array).orElse(null);
            if (parts == null || !readOnly(parts) || parts.getInitializer().isEmpty()) {
                return false;
            }
            array = Nodes.unwrap(parts.getInitializer().get());
        }
        if (!(array instanceof MethodCallExpr split) || !split.getNameAsString().equals("split")
                || !RegexArguments.firstIsPattern(split) || split.getArguments().size() != 1) {
            return false;
        }
        Character separator = FullMatchChecks.string(split.getArgument(0)).map(RegexArguments::separator).orElse(null);
        Node input = split.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        if (separator == null || Character.isDigit(separator) || !InclusiveArrayBound.stable(input)
                || LocalTypes.declaredType(input).filter("String"::equals).isEmpty()) {
            return false;
        }
        int width = Long.toString(maximum).length() - 1;
        return new FullMatchChecks(pattern -> RegexFacts.analyze(pattern, separator)
                .filter(facts -> facts.length() > 0 && facts.fields().complete() && facts.runs().longest() <= width)
                .isPresent(), true).proven(split, input);
    }

    private static boolean constrained(Expression text, MethodCallExpr parse, Predicate<String> test, boolean selectColumn) {
        MethodCallExpr site = parse;
        if (text instanceof ArrayAccessExpr element) {
            Expression array = Nodes.unwrap(element.getName());
            if (array.isNameExpr()) {
                VariableDeclarator parts = LocalTypes.stableLocal(array).orElse(null);
                if (parts == null || !readOnly(parts) || parts.getInitializer().isEmpty()) {
                    return false;
                }
                array = Nodes.unwrap(parts.getInitializer().get());
            }
            if (!(array instanceof MethodCallExpr split) || !split.getNameAsString().equals("split")
                    || !RegexArguments.firstIsPattern(split) || split.getScope().isEmpty()) {
                return false;
            }
            if (selectColumn) {
                Long index = ConstantOperations.number(element.getIndex());
                String separator = FullMatchChecks.string(split.getArgument(0)).orElse("");
                if (split.getArguments().size() != 1 || index == null || index < 0 || index > 1
                        || separator.length() != 1 || "/,;:_@-".indexOf(separator.charAt(0)) < 0) {
                    return false;
                }
                Predicate<String> part = test;
                boolean required = containsSeparator(split, separator);
                test = regex -> selectedColumn(regex, separator.charAt(0), index, required, part);
            }
            site = split;
            text = Nodes.unwrap(split.getScope().get());
        }
        Node declared = LocalTypes.findDeclaration(text).orElse(null);
        return InclusiveArrayBound.stable(declared) && LocalTypes.declaredType(declared).filter("String"::equals).isPresent()
                && new FullMatchChecks(test, selectColumn).proven(site, declared);
    }

    private static boolean fits(String pattern, long maximum) {
        return RegexFacts.analyze(pattern, '/').filter(facts -> facts.digits() && facts.length() > 0
                && facts.runs().maximum() < Long.MAX_VALUE && facts.runs().maximum() <= maximum).isPresent();
    }

    private static boolean containsSeparator(MethodCallExpr split, String separator) {
        Node source = split.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        return source != null && Guards.isProven(split, (condition, truth) ->
                truth && condition instanceof MethodCallExpr call && call.getNameAsString().equals("contains")
                        && call.getArguments().size() == 1
                        && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == source
                        && FullMatchChecks.string(call.getArgument(0)).filter(separator::equals).isPresent(),
                assertion -> false);
    }

    private static boolean selectedColumn(String pattern, char separator, long index, boolean required,
                                          Predicate<String> test) {
        if (pattern.length() > 2048) {
            return false;
        }
        int cut = pattern.indexOf(separator);
        if (cut < 0) {
            // Альтернативу без разделителя исключает предшествующая проверка contains.
            return excludesSeparator(pattern, separator) && (required || index == 0 && test.test(pattern));
        }
        if (cut != pattern.lastIndexOf(separator) || hasTopLevelChoice(pattern)) {
            return false;
        }
        String left = pattern.substring(0, cut);
        String right = pattern.substring(cut + 1);
        // Обе части должны быть самостоятельными выражениями. В частности, /? не задаёт границу поля.
        return excludesSeparator(left, separator) && excludesSeparator(right, separator)
                && test.test(index == 0 ? left : right);
    }

    private static boolean excludesSeparator(String pattern, char separator) {
        return RegexFacts.analyze(pattern, separator).filter(facts -> !facts.canSeparate()).isPresent();
    }

    private static boolean hasTopLevelChoice(String pattern) {
        int depth = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (current == '\\') {
                i++;
            } else if (current == '(') {
                depth++;
            } else if (current == ')') {
                depth--;
            } else if (current == '|' && depth == 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean linear(Node sink) {
        return sink instanceof ArrayCreationExpr array && array.getLevels().size() == 1
                || sink instanceof MethodCallExpr call && LINEAR.contains(call.getNameAsString());
    }

    private static boolean decimalParser(MethodCallExpr parse) {
        return parse.getNameAsString().equals("parseInt") && MethodCalls.isStaticCallOn(parse, "java.lang.Integer")
                || parse.getNameAsString().equals("parseLong") && MethodCalls.isStaticCallOn(parse, "java.lang.Long");
    }

    private static boolean shortDigits(String pattern) {
        return RegexFacts.analyze(pattern, '/').filter(facts -> facts.runs().longest() <= SMALL_DIGITS).isPresent();
    }

    private static boolean readOnly(VariableDeclarator parts) {
        BlockStmt block = parts.findAncestor(BlockStmt.class).orElse(null);
        if (block == null) {
            return false;
        }
        for (NameExpr use : block.findAll(NameExpr.class)) {
            if (!parts.getNameAsString().equals(use.getNameAsString()) || LocalTypes.findDeclaration(use).orElse(null) != parts) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof ForEachStmt loop && loop.getIterable() == use) {
                continue;
            }
            if (parent instanceof ArrayAccessExpr access && access.getName() == use
                    && access.getParentNode().filter(node -> node instanceof MethodCallExpr).isPresent()) {
                continue;
            }
            if (!(parent instanceof FieldAccessExpr field) || field.getScope() != use || !field.getNameAsString().equals("length")) {
                return false;
            }
        }
        return true;
    }
}
