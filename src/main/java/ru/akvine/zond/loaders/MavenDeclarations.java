package ru.akvine.zond.loaders;

import ru.akvine.zond.loaders.MavenClasspathResolver.Dependency;
import ru.akvine.zond.parsers.XmlElement;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ru.akvine.zond.parsers.MavenExpressions.resolve;

/** Maven сначала наследует объявления, затем подставляет свойства конечного проекта. */
public record MavenDeclarations(List<Template> direct, List<Template> managed, MavenDeclarations parent) {
    public static final MavenDeclarations EMPTY = new MavenDeclarations(List.of(), List.of(), null);

    /** Сохраняем только поля зависимости. Дерево родительского XML после чтения больше не нужно. */
    public record Template(String group, String artifact, String version, String scope, String type,
                           String classifier, String optional, Set<String> exclusions) {
        public static Template from(XmlElement element) {
            Set<String> blocked = new LinkedHashSet<>();
            for (XmlElement block : element.children("exclusions")) {
                for (XmlElement exclusion : block.children("exclusion")) {
                    blocked.add(exclusion.childText("groupId") + ":" + exclusion.childText("artifactId"));
                }
            }
            return new Template(element.childText("groupId"), element.childText("artifactId"),
                    element.childText("version"), element.childText("scope"), element.childText("type"),
                    element.childText("classifier"), element.childText("optional"), Set.copyOf(blocked));
        }

        public String key() {
            return group + ":" + artifact + ":" + (type.isEmpty() ? "jar" : type) + ":" + classifier;
        }

        public Dependency evaluate(Map<String, String> properties) {
            String extension = resolve(type, properties);
            String qualifier = resolve(classifier, properties);
            if ("test-jar".equals(extension)) {
                extension = "jar";
                if (qualifier.isEmpty()) {
                    qualifier = "tests";
                }
            }
            return new Dependency(resolve(group, properties), resolve(artifact, properties), resolve(version, properties),
                    resolve(scope, properties), extension.isEmpty() ? "jar" : extension,
                    Boolean.parseBoolean(resolve(optional, properties)), resolveExclusions(properties), qualifier, false);
        }

        public Set<String> resolveExclusions(Map<String, String> properties) {
            if (exclusions.isEmpty()) {
                return Set.of();
            }
            Set<String> result = new LinkedHashSet<>();
            for (String value : exclusions) {
                result.add(resolve(value, properties));
            }
            return Set.copyOf(result);
        }
    }

    public static MavenDeclarations read(XmlElement project, List<XmlElement> profiles, MavenDeclarations parent) {
        List<Template> direct = new ArrayList<>();
        List<Template> managed = new ArrayList<>();
        add(project, direct, managed);
        for (XmlElement profile : profiles) {
            add(profile, direct, managed);
        }
        if (direct.isEmpty() && managed.isEmpty()) {
            return parent;
        }
        return profiles.isEmpty() ? new MavenDeclarations(List.copyOf(direct), List.copyOf(managed), parent)
                : new MavenDeclarations(mergeProfiles(direct), mergeProfiles(managed), parent);
    }

    /** Активный профиль заменяет одноимённую запись в этом POM до наследования и интерполяции. */
    public static List<Template> mergeProfiles(List<Template> templates) {
        Map<String, Template> result = new LinkedHashMap<>();
        for (Template template : templates) {
            result.put(template.key(), template);
        }
        return List.copyOf(result.values());
    }

    public static void add(XmlElement owner, List<Template> direct, List<Template> managed) {
        collect(owner, direct);
        owner.child("dependencyManagement").ifPresent(block -> collect(block, managed));
    }

    public static void collect(XmlElement owner, List<Template> target) {
        for (XmlElement block : owner.children("dependencies")) {
            for (XmlElement dependency : block.children("dependency")) {
                target.add(Template.from(dependency));
            }
        }
    }

    public List<Dependency> evaluate(Map<String, String> properties, boolean management) {
        Map<String, Dependency> entries = new LinkedHashMap<>();
        for (MavenDeclarations declarations = this; declarations != null; declarations = declarations.parent()) {
            List<Template> templates = management ? declarations.managed() : declarations.direct();
            for (Template template : templates) {
                Dependency dependency = template.evaluate(properties);
                entries.putIfAbsent(dependency.key(), dependency);
            }
        }
        return List.copyOf(entries.values());
    }
}
