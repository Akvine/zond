package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.text.StringBranches;
import ru.akvine.zond.rules.support.text.StringDefaults;
import ru.akvine.zond.rules.support.text.StringElements;
import ru.akvine.zond.rules.support.text.SwitchValues;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Параметры, значения которых могут без замены попасть в заданное выражение при конкретном вызове. */
public final class InputParameters {
    private static final int MAX_EXPRESSIONS = 64;
    private static final int MAX_DEPTH = 12;
    private static final Set<String> STRING_COPIES = Set.of("toCharArray", "getBytes", "trim", "strip");
    private final LocalDefinitions definitions;
    private final CallableDeclaration<?> owner;
    private final ArgumentFacts facts;
    private final List<Parameter> result = new ArrayList<>();
    private int remaining = MAX_EXPRESSIONS;

    public InputParameters(CallableDeclaration<?> owner, ArgumentFacts facts) {
        this.owner = owner;
        this.facts = facts;
        this.definitions = new LocalDefinitions(owner, facts);
    }

    public static List<Parameter> of(Expression input, CallableDeclaration<?> owner, ArgumentFacts facts) {
        InputParameters sources = new InputParameters(owner, facts);
        if (facts.reachable(input, owner)) {
            sources.read(input, 0);
        }
        return sources.result;
    }

    public void read(Expression input, int depth) {
        if (depth >= MAX_DEPTH || --remaining < 0) {
            return;
        }
        Expression value = Nodes.unwrap(input);
        if (value instanceof NameExpr name) {
            reference(name, depth);
        } else if (value.isCastExpr() && value.asCastExpr().getType().isReferenceType()) {
            read(value.asCastExpr().getExpression(), depth + 1);
        } else if (value instanceof ConditionalExpr choice) {
            Boolean known = facts.condition(choice.getCondition()).orElse(null);
            if (!Boolean.FALSE.equals(known)) {
                read(choice.getThenExpr(), depth + 1);
            }
            if (!Boolean.TRUE.equals(known)) {
                read(choice.getElseExpr(), depth + 1);
            }
        } else if (value instanceof SwitchExpr selection) {
            for (Expression branch : SwitchValues.results(selection, facts)) {
                read(branch, depth + 1);
            }
        } else if (value instanceof ArrayAccessExpr access) {
            indexed(access, depth);
        } else if (value instanceof MethodCallExpr call) {
            call(call, depth);
        }
    }

    public void call(MethodCallExpr call, int depth) {
        String name = call.getNameAsString();
        if (name.equals("requireNonNull") && !call.getArguments().isEmpty()
                && LibrarySymbols.on(call, "java.util.Objects")) {
            read(call.getArgument(0), depth + 1);
        } else if (STRING_COPIES.contains(name) && call.getScope().isPresent()
                && (call.getArguments().isEmpty() || name.equals("getBytes") && call.getArguments().size() == 1)
                && LocalTypes.typeOf(call.getScope().get()).filter("String"::equals).isPresent()) {
            read(call.getScope().get(), depth + 1);
        } else {
            Expression element = StringElements.element(call, facts);
            StringDefaults defaults = StringDefaults.of(call);
            if (element != null) {
                read(element, depth + 1);
            } else if (defaults != null) {
                defaults(defaults, depth);
            } else if (name.equals("get") && call.getArguments().size() == 1 && indexed(call, depth)) {
                return;
            } else if (name.equals("get") && call.getArguments().isEmpty() || StringBranches.boundMethod(call) != null) {
                CallFrame frame = new CallFrame(facts, definitions, null, null, null);
                for (StringBranches.Value branch : StringBranches.possible(call, frame).values()) {
                    if (branch.origin() instanceof NameExpr nameExpr && Nodes.isInside(nameExpr, owner)) {
                        reference(nameExpr, depth + 1);
                    }
                }
            }
        }
    }

    public boolean indexed(Expression input, int depth) {
        StringElements.Cells cells = StringElements.cells(input);
        if (cells == null) {
            return false;
        }
        Expression selected = cells.selected(cells.index(), facts);
        if (selected != null) {
            read(selected, depth + 1);
        } else if (facts.constant(cells.index()).isEmpty() && cells.values().size() <= MAX_DEPTH) {
            for (Expression candidate : cells.values()) {
                read(candidate, depth + 1);
            }
        }
        return true;
    }

    public void defaults(StringDefaults defaults, int depth) {
        Boolean absent = defaults.primary() == null ? Boolean.TRUE : facts.nullness(defaults.primary()).orElse(null);
        if (!Boolean.TRUE.equals(absent)) {
            read(defaults.primary(), depth + 1);
        }
        if (!defaults.primaryRequired() && !Boolean.FALSE.equals(absent)) {
            Expression fallback = defaults.fallback();
            if (defaults.lazy()) {
                Expression supplier = LocalTypes.initialExpression(fallback);
                if (supplier.isLambdaExpr()) {
                    supplier.asLambdaExpr().getExpressionBody().ifPresent(body -> read(body, depth + 1));
                }
            } else {
                read(fallback, depth + 1);
            }
        }
    }

    public void reference(NameExpr name, int depth) {
        Node declared = LocalTypes.findDeclaration(name).orElse(null);
        if (declared == null) {
            return;
        }
        if (!ConstantValues.isReassigned(declared)) {
            source(declared, depth);
            return;
        }
        Set<Node> writes = definitions.reaching(name);
        if (writes.size() <= MAX_DEPTH) {
            for (Node write : writes) {
                if (write == declared || LocalDefinitions.sameTarget(write, declared)) {
                    source(write, depth);
                }
            }
        }
    }

    public void source(Node declaration, int depth) {
        if (declaration instanceof Parameter parameter && !parameter.isVarArgs()
                && parameter.getParentNode().orElse(null) == owner) {
            if (result.stream().noneMatch(candidate -> candidate == parameter)) {
                result.add(parameter);
            }
            return;
        }
        Expression source = LocalDefinitions.writtenValue(declaration);
        if (source != null && Nodes.isInside(source, owner)) {
            read(source, depth + 1);
        }
    }
}
