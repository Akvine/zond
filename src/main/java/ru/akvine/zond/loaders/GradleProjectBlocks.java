package ru.akvine.zond.loaders;

import ru.akvine.zond.parsers.GradleScript;
import ru.akvine.zond.parsers.GradleScript.Scoped;
import ru.akvine.zond.parsers.GradleScript.Statement;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Область действия деклараций Gradle. Неизвестный динамический селектор не распространяем на всю сборку. */
public final class GradleProjectBlocks {
    private static final Pattern GROUP = Pattern.compile(
            "(?:(?:val|def)\\s+|ext\\.)?(\\w+)\\s*=\\s*subprojects\\.(?:findAll|filter)");
    private static final Pattern NAME = Pattern.compile(
            "(!?)\\s*it\\.name\\.(startsWith|endsWith|equals)\\s*\\(\\s*['\"]([\\w.-]+)['\"]\\s*\\)");
    private static final Pattern PROJECT = Pattern.compile(
            "project\\(\\s*['\"]:?([\\w.:-]+)['\"]\\s*\\)");
    private static final Pattern CONFIGURE = Pattern.compile("configure\\s*\\(\\s*(.+)\\s*\\)");
    private static final Pattern DIFFERENCE = Pattern.compile(
            "(subprojects|allprojects)\\s*-\\s*(project\\(.*\\))");
    private static final Pattern ROOT_AND_GROUP = Pattern.compile(
            "\\[\\s*rootProject\\s*]\\s*\\+\\s*(\\w+)");
    private final List<Scoped> declarations;
    private final Map<String, NameFilter> filters = new HashMap<>();

    public record NameFilter(String operation, String value, boolean exclude) {
        public boolean matches(String name) {
            boolean matches = switch (operation) {
                case "startsWith" -> name.startsWith(value);
                case "endsWith" -> name.endsWith(value);
                default -> name.equals(value);
            };
            return matches != exclude;
        }
    }

    public GradleProjectBlocks(String script) {
        declarations = GradleScript.scoped(script);
        for (Scoped item : declarations) {
            if (item.blocks().isEmpty()) {
                continue;
            }
            Matcher group = GROUP.matcher(item.blocks().getLast());
            Matcher test = NAME.matcher(item.statement().text());
            if (group.matches() && test.matches()) {
                filters.put(group.group(1), new NameFilter(test.group(2), test.group(3), !test.group(1).isEmpty()));
            }
        }
    }

    public List<Statement> applicable(GradleLayout layout, Path owner, Path module) {
        boolean child = !module.equals(owner);
        List<Statement> selected = new ArrayList<>();
        Map<String, Boolean> accepted = new HashMap<>();
        for (Scoped item : declarations) {
            boolean targeted = false;
            boolean applicable = true;
            for (String block : item.blocks()) {
                if (block.equals("buildscript") || block.equals("pluginManagement")
                        || child && (block.startsWith("if ") || block.startsWith("if(") || block.equals("else"))) {
                    applicable = false;
                    break;
                }
                if (selector(block)) {
                    targeted = true;
                    if (!accepted.computeIfAbsent(block, key -> matches(layout, owner, module, key))) {
                        applicable = false;
                        break;
                    }
                }
            }
            if (applicable && (targeted || !child)) {
                selected.add(item.statement());
            }
        }
        return selected;
    }

    public static boolean selector(String header) {
        return header.equals("subprojects") || header.equals("allprojects")
                || header.startsWith("project(") || header.startsWith("configure(")
                || header.startsWith("configure (");
    }

    public boolean matches(GradleLayout layout, Path owner, Path module, String header) {
        boolean root = module.equals(owner);
        Matcher configured = CONFIGURE.matcher(header);
        String target = configured.matches() ? configured.group(1).strip() : header;
        Matcher project = PROJECT.matcher(target);
        if (project.matches()) {
            return module.equals(layout.project(owner, project.group(1)));
        }
        Matcher except = DIFFERENCE.matcher(target);
        if (except.matches()) {
            Matcher excluded = PROJECT.matcher(except.group(2));
            return excluded.matches() && (!root || except.group(1).equals("allprojects"))
                    && !module.equals(layout.project(owner, excluded.group(1)));
        }
        Matcher combined = ROOT_AND_GROUP.matcher(target);
        if (combined.matches()) {
            if (root) {
                return true;
            }
            target = combined.group(1);
        }
        if (target.equals("allprojects") || target.equals("subprojects") && !root) {
            return true;
        }
        NameFilter filter = filters.get(target);
        return !root && filter != null && filter.matches(layout.nameOf(module));
    }
}
