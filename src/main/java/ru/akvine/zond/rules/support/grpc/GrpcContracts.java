package ru.akvine.zond.rules.support.grpc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.protobuf.ProtoDocument;
import ru.akvine.zond.rules.support.protobuf.ProtoIndex;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Сопоставляет Java-реализацию RPC с конкретным сервисом в пакете и модуле схемы. */
public final class GrpcContracts {
    public record Contract(Path file, String javaPackage, ProtoDocument.Rpc method) {
    }

    private final Map<String, List<Contract>> services = new HashMap<>();
    private final Modules modules;

    private GrpcContracts(ScanContext context) {
        modules = Modules.of(context.sources());
        for (ProtoDocument document : ProtoIndex.files(context)) {
            for (ProtoDocument.Rpc rpc : document.methods()) {
                String key = rpc.service() + "." + javaMethod(rpc.method());
                services.computeIfAbsent(key, name -> new ArrayList<>())
                        .add(new Contract(document.file(), document.javaPackage(), rpc));
            }
        }
    }

    public static GrpcContracts of(ScanContext context) {
        return context.indexes().module(GrpcContracts.class, () -> new GrpcContracts(context));
    }

    public Optional<ProtoDocument.Rpc> response(MethodDeclaration method, Parameter observer) {
        if (method.getParameters().size() != 2 || method.getParameter(1) != observer || !method.getType().isVoidType()) {
            return Optional.empty();
        }
        ClassOrInterfaceDeclaration owner = Messaging.ownerOf(method).orElse(null);
        CompilationUnit unit = method.findCompilationUnit().orElse(null);
        if (owner == null || unit == null) {
            return Optional.empty();
        }
        List<ClassOrInterfaceType> interfaces = new ArrayList<>(owner.getExtendedTypes());
        interfaces.addAll(owner.getImplementedTypes());
        Contract found = null;
        for (ClassOrInterfaceType type : interfaces) {
            String name = qualified(type, unit);
            int separator = name.lastIndexOf('.');
            if (separator <= 0) {
                continue;
            }
            String outer = name.substring(0, separator);
            String base = outer.substring(outer.lastIndexOf('.') + 1);
            if (!base.endsWith("Grpc")) {
                continue;
            }
            String service = base.substring(0, base.length() - 4);
            String binding = name.substring(separator + 1);
            if (!binding.equals(service + "ImplBase") && !binding.equals("AsyncService")) {
                continue;
            }
            String key = service + "." + method.getNameAsString();
            for (Contract contract : services.getOrDefault(key, List.of())) {
                if (!visible(unit, outer, base, contract.javaPackage())
                        || Modules.fileOf(method).filter(file -> modules.areSeparate(file, contract.file())).isPresent()) {
                    continue;
                }
                if (found != null && found != contract) {
                    return Optional.empty();
                }
                found = contract;
            }
        }
        return Optional.ofNullable(found).map(Contract::method).filter(rpc -> !rpc.streamInput());
    }

    private String qualified(ClassOrInterfaceType parent, CompilationUnit unit) {
        String name = parent.getNameWithScope();
        if (name.contains(".")) {
            return name;
        }
        return unit.getImports().stream().filter(item -> !item.isAsterisk()
                        && item.getNameAsString().endsWith("." + name))
                .map(item -> item.getNameAsString()).findFirst().orElse(name);
    }

    private boolean visible(CompilationUnit unit, String written, String base, String expected) {
        if (written.contains(".")) {
            return written.equals(expected + "." + base);
        }
        Optional<String> explicit = unit.getImports().stream().filter(item -> !item.isAsterisk()
                        && item.getNameAsString().endsWith("." + base))
                .map(item -> item.getNameAsString()).findFirst();
        if (explicit.isPresent()) {
            return explicit.get().equals(expected + "." + base);
        }
        return unit.getPackageDeclaration().map(declaration -> declaration.getNameAsString()).orElse("").equals(expected)
                || unit.getImports().stream().anyMatch(item -> !item.isStatic() && item.isAsterisk()
                && item.getNameAsString().equals(expected));
    }

    private String javaMethod(String rpc) {
        StringBuilder method = new StringBuilder();
        boolean upper = false;
        for (int index = 0; index < rpc.length(); index++) {
            char current = rpc.charAt(index);
            if (current == '_') {
                upper = true;
            } else {
                method.append(index == 0 ? Character.toLowerCase(current) : upper ? Character.toUpperCase(current) : current);
                upper = false;
            }
        }
        return method.toString();
    }
}
