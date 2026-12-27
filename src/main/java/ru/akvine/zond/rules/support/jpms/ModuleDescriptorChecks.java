package ru.akvine.zond.rules.support.jpms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.modules.ModuleDirective;
import com.github.javaparser.ast.modules.ModuleExportsDirective;
import com.github.javaparser.ast.modules.ModuleOpensDirective;
import com.github.javaparser.ast.modules.ModuleProvidesDirective;
import com.github.javaparser.ast.modules.ModuleRequiresDirective;
import com.github.javaparser.ast.modules.ModuleUsesDirective;
import ru.akvine.zond.rules.files.JavaCompilation;
import ru.akvine.zond.rules.support.jpms.ModuleChecks.Kind;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Инварианты module-info.java без загрузки анализируемого приложения. */
public final class ModuleDescriptorChecks {
    private final ModuleChecks checks;
    private final NamedModule module;
    private final Set<String> uses = new HashSet<>();
    private final Set<String> services = new HashSet<>();
    private final Set<String> exports = new HashSet<>();
    private final Set<String> opens = new HashSet<>();

    public ModuleDescriptorChecks(ModuleChecks checks, NamedModule module) {
        this.checks = checks;
        this.module = module;
    }

    public Set<String> uses() {
        return Set.copyOf(uses);
    }

    public void check(JavaCompilation compilation) {
        int level = languageLevel(compilation);
        if (level > 0 && level < 9 && module.descriptor().path().toString().replace('\\', '/').contains("/src/main/java/")) {
            report(Kind.VERSION, module.declaration(), "Для описания модуля требуется Java 9 или новее. "
                    + "Исходники основного набора компилируются с уровнем " + level + ".");
        }
        for (ModuleDirective directive : module.declaration().getDirectives()) {
            if (directive instanceof ModuleRequiresDirective dependency) {
                requires(dependency, level);
            } else if (directive instanceof ModuleExportsDirective exported) {
                access(exported, exported.getName(), exported.getModuleNames(), false);
            } else if (directive instanceof ModuleOpensDirective opened) {
                access(opened, opened.getName(), opened.getModuleNames(), true);
            } else if (directive instanceof ModuleUsesDirective request) {
                uses(request);
            } else if (directive instanceof ModuleProvidesDirective provider) {
                provides(provider);
            }
        }
    }

    private int languageLevel(JavaCompilation compilation) {
        if (compilation.release().declared()) {
            return compilation.release().value();
        }
        return compilation.source().declared() ? compilation.source().value() : compilation.explicitTarget();
    }

    private void requires(ModuleRequiresDirective edge, int level) {
        String name = edge.getName().asString();
        if (module.dependencies().get(name) != edge) {
            report(Kind.REQUIREMENT, edge, "Модуль " + name + " уже указан в requires.");
        }
        // Начиная с Java 23 у transitive для java.base изменилась семантика (предварительная возможность).
        if (name.equals("java.base") && (edge.isStatic() || edge.isTransitive() && level > 0 && level < 23)) {
            report(Kind.BASE, edge, "Зависимость от java.base возникает автоматически. "
                    + "Эта версия Java запрещает выбранный модификатор для java.base.");
        }
    }

    private void access(ModuleDirective directive, Name name, List<Name> targets, boolean reflection) {
        String pkg = name.asString();
        if (reflection && module.declaration().isOpen()) {
            report(Kind.OPEN, directive, "В open module все пакеты уже открыты. Удалите отдельную директиву opens.");
            return;
        }
        if (!(reflection ? opens : exports).add(pkg)) {
            report(Kind.PACKAGE, directive, "Объедините адресатов повторной директивы "
                    + (reflection ? "opens " : "exports ") + pkg + ".");
            return;
        }
        if (!reflection && !module.declares(pkg) && !module.sources().isEmpty()) {
            report(Kind.EMPTY, directive, "В исходниках модуля " + module.name() + " отсутствует пакет " + pkg
                    + ". Проверьте имя пакета и генерацию исходников при сборке.");
        }
        Set<String> seen = new HashSet<>();
        for (Name target : targets) {
            if (!seen.add(target.asString())) {
                report(Kind.RECIPIENT, target, "Модуль " + target.asString() + " повторяется в списке to для " + pkg + ".");
            }
        }
    }

    private void uses(ModuleUsesDirective request) {
        String service = resolve(request.getName());
        if (service.isEmpty()) {
            return;
        }
        if (!uses.add(service)) {
            report(Kind.USES, request, "Сервис " + service + " уже объявлен в uses.");
        } else if (checks.names().declaration(service) instanceof EnumDeclaration) {
            report(Kind.ENUM_SERVICE, request, "Сервис " + service + " объявлен как enum. "
                    + "Задайте тип контракта, который реализуют поставщики.");
        }
    }

    private void provides(ModuleProvidesDirective directive) {
        String service = resolve(directive.getName());
        if (service.isEmpty()) {
            return;
        }
        if (!services.add(service)) {
            report(Kind.PROVIDES, directive, "Для " + service + " уже задан provides. "
                    + "Объедините реализации в одном списке with.");
            return;
        }
        Set<String> providers = new HashSet<>();
        for (Name name : directive.getWith()) {
            String provider = resolve(name);
            if (provider.isEmpty()) {
                continue;
            }
            if (!providers.add(provider)) {
                report(Kind.PROVIDES, name, "Класс " + provider + " повторяется в списке провайдеров " + service + ".");
            } else {
                ServiceProviders.check(checks, module, name, service, provider);
            }
        }
    }

    private String resolve(Name name) {
        return checks.names().resolve(name.asString(), module.descriptor().unit());
    }

    private void report(Kind kind, Node node, String message) {
        checks.add(kind, module.descriptor(), node, message);
    }
}
