package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Отделяет чтение MultipartFile от передачи его содержимого на запись. */
public final class UploadStorage {
    private static final Set<String> DIRECT = Set.of("transferTo", "write");
    private static final Set<String> READ = Set.of("getBytes", "getInputStream", "getResource");
    private static final Set<String> WRITE = Set.of("write", "copy", "writeBytes", "writeByteArrayToFile",
            "copyInputStreamToFile", "save", "store", "upload", "putObject", "persist", "writeTo");

    private UploadStorage() {
    }

    public static Optional<MethodCallExpr> firstUse(List<MethodCallExpr> calls, Parameter parameter) {
        for (MethodCallExpr call : calls) {
            String name = call.getNameAsString();
            if (DIRECT.contains(name) && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == parameter) {
                return Optional.of(call);
            }
            if (name.equals("transferTo") && call.getScope().isPresent()) {
                MethodCallExpr read = content(call.getScope().get(), parameter, 0);
                if (read != null) {
                    return Optional.of(read);
                }
            }
            if (WRITE.contains(name)) {
                for (Expression argument : call.getArguments()) {
                    MethodCallExpr read = content(argument, parameter, 0);
                    if (read != null) {
                        return Optional.of(read);
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static MethodCallExpr content(Expression value, Parameter parameter, int depth) {
        if (depth > 8) {
            return null;
        }
        Expression current = Nodes.unwrap(value);
        if (current instanceof MethodCallExpr call && READ.contains(call.getNameAsString())
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == parameter) {
            return call;
        }
        if (current instanceof ObjectCreationExpr wrapper && wrapper.getArguments().size() == 1) {
            return content(wrapper.getArgument(0), parameter, depth + 1);
        }
        if (current instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            return content(call.getScope().get(), parameter, depth + 1);
        }
        if (current.isNameExpr()) {
            return LocalTypes.stableLocal(current).flatMap(VariableDeclarator::getInitializer)
                    .map(initializer -> content(initializer, parameter, depth + 1)).orElse(null);
        }
        return null;
    }
}
