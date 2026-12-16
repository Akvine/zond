package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.types.ResolvedType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.GenericSignatures;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.List;

@Component
public class RedundantReturnCastRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.REDUNDANT_RETURN_CAST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Находит явное приведение результата вызова к уже возвращаемому ссылочному типу";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (CastExpr cast : sourceFile.nodesOf(CastExpr.class)) {
            if (Nodes.unwrap(cast.getExpression()) instanceof MethodCallExpr call && redundant(cast, call)) {
                violations.add(violation(sourceFile, cast, "Вызов " + call.getNameAsString()
                        + " уже возвращает " + cast.getType().asString() + ". Явное приведение избыточно"));
            }
        }
        return violations;
    }

    public boolean redundant(CastExpr cast, MethodCallExpr call) {
        if (!cast.getType().isClassOrInterfaceType() || !cast.getType().getAnnotations().isEmpty()
                || cast.getType().asClassOrInterfaceType().getTypeArguments().isPresent()) {
            return false;
        }
        synchronized (Types.class) {
            try {
                ResolvedType target = Types.resolve(cast.getType()).orElse(null);
                if (target == null || !target.isReferenceType()) {
                    return false;
                }
                GenericSignatures.Signature signature = GenericSignatures.of(call).orElse(null);
                // Метод с собственным параметром типа может зависеть от контекста выражения.
                if (signature == null || !signature.result().isReferenceType()
                        || signature.owner().startsWith("java.lang.invoke.")
                        || Types.bytecodeMethod(call).filter(method -> method.getTypeParameters().isEmpty()).isEmpty()) {
                    return false;
                }
                return target.asReferenceType().typeParametersValues().isEmpty()
                        && target.describe().equals(signature.result().describe())
                        && Types.resolve(call).filter(type -> type.describe().equals(target.describe())).isPresent();
            } catch (RuntimeException | StackOverflowError ignored) {
                return false;
            }
        }
    }
}
