package ru.akvine.zond.rules.support.modulith;

import ru.akvine.zond.rules.support.architecture.ProjectTypeUses.Declaration;
import ru.akvine.zond.rules.support.modulith.ModulithAnalysis.Kind;
import ru.akvine.zond.rules.support.modulith.ModulithLayout.Boundary;

import java.util.Optional;
import java.util.Set;

/** Решение о доступе учитывает одновременно именованный интерфейс и договорённость исходного модуля. */
public final class ModulithAccess {
    public record Contract(String module, String api) {
        public static Contract parse(String text) {
            int split = text.indexOf("::");
            return split < 0 ? new Contract(text.trim(), "")
                    : new Contract(text.substring(0, split).trim(), text.substring(split + 2).trim());
        }

        public boolean matches(Set<String> names) {
            return switch (api) {
                case "*" -> names.stream().anyMatch(name -> !name.isEmpty());
                case "**" -> !names.isEmpty();
                default -> names.contains(api) || names.contains("*");
            };
        }
    }

    private final ModulithLayout layout;
    private final ModulithExports exports;
    private final Set<String> shared;

    public ModulithAccess(ModulithLayout layout, ModulithExports exports, Set<String> shared) {
        this.layout = layout;
        this.exports = exports;
        this.shared = shared;
    }

    public Optional<String> invalid(Boundary source) {
        for (String item : source.allowed().orElse(Set.of()).stream().sorted().toList()) {
            Contract contract = Contract.parse(item);
            Boundary target = layout.module(contract.module());
            if (target == null) {
                return Optional.of("Для " + source.id() + " не найден модуль " + contract.module()
                        + ". Проверьте идентификатор модуля и полноту исходников");
            }
            if (!exports.declares(target, contract.api())) {
                return Optional.of("В " + contract.module() + " не найден именованный интерфейс " + contract.api()
                        + ". Проверьте @NamedInterface и allowedDependencies в " + source.id());
            }
        }
        return Optional.empty();
    }

    public Optional<Kind> violation(Boundary source, Boundary target, Declaration type) {
        Set<String> api = exports.exports(type);
        boolean exposed = !api.isEmpty();
        if (source.allowed().isPresent()) {
            boolean mentions = shared.contains(target.id());
            boolean allowed = mentions && api.contains("");
            for (String item : source.allowed().get()) {
                Contract contract = Contract.parse(item);
                if (contract.module().equals(target.id())) {
                    mentions = true;
                    allowed |= contract.matches(api);
                }
            }
            if (!allowed) {
                return Optional.of(mentions && !exposed ? Kind.INTERNAL : Kind.RESTRICTED);
            }
        }
        if (target.open() || source.childOf(target)) {
            return Optional.empty();
        }
        if (!exposed) {
            return Optional.of(Kind.INTERNAL);
        }
        if (!target.parent().isEmpty() && !target.parent().equals(source.pack())
                && !target.parent().equals(source.parent())) {
            return Optional.of(Kind.NESTED);
        }
        return Optional.empty();
    }
}
