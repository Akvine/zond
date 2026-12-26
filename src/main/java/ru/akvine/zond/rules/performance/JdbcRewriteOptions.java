package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LiteralStringValueExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.JdbcDatabases;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryConstants;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Связывает параметр драйвера с конкретным пулом или объектом Properties. */
public final class JdbcRewriteOptions {
    private static final Pattern ARGUMENT = Pattern.compile("[?&;]([^?&;=\\s]+)=([^&;\\s]+)");
    private static final Pattern ENABLED = Pattern.compile("(?i)(?:\\$\\{[^:{}]+:)?(?:true|1)}?");
    private static final Set<String> SETTERS = Set.of("setProperty", "put", "addDataSourceProperty");
    private static final Set<String> URL_SETTERS = Set.of("seturl", "setjdbcurl");
    private static final List<String> POOLS = List.of("", "datasourceproperties.", "hikari.datasourceproperties.",
            "properties.", "hikari.", "connectionproperties.");
    private final Map<Path, ConfigFile> files = new HashMap<>();

    public JdbcRewriteOptions(ScanContext context) {
        for (ConfigFile file : context.configFiles()) {
            files.put(file.path(), file);
        }
    }

    public boolean enabled(JdbcDatabases.Url address, String option) {
        Optional<Boolean> fromUrl = optionInUrl(address.text(), option);
        if (fromUrl.isPresent()) {
            return fromUrl.get();
        }
        if (address.literal().isPresent()) {
            return inCode(address.literal().get(), option);
        }
        ConfigFile file = files.get(address.file());
        if (file != null) {
            for (List<ConfigProperty> document : file.documents()) {
                for (ConfigProperty property : document) {
                    if (property.line() == address.line() && address.text().equals(property.value())) {
                        return configured(document, property.key(), option);
                    }
                }
            }
        }
        return false;
    }

    private Optional<Boolean> optionInUrl(String address, String option) {
        Matcher arguments = ARGUMENT.matcher(address);
        Boolean value = null;
        while (arguments.find()) {
            if (option.equalsIgnoreCase(arguments.group(1))) {
                value = ENABLED.matcher(arguments.group(2).replaceFirst("}}$", "}")).matches();
            }
        }
        return Optional.ofNullable(value);
    }

    private boolean configured(List<ConfigProperty> document, String address, String option) {
        String prefix = ConfigKeys.normalize(address.substring(0, address.lastIndexOf('.') + 1));
        String property = ConfigKeys.normalize(option);
        for (int index = document.size() - 1; index >= 0; index--) {
            ConfigProperty entry = document.get(index);
            String key = ConfigKeys.normalize(entry.key());
            if (!key.startsWith(prefix)) {
                continue;
            }
            String suffix = key.substring(prefix.length()).replace("[", ".").replace("]", "");
            for (String pool : POOLS) {
                if (suffix.equals(pool + property)) {
                    return ENABLED.matcher(entry.value()).matches();
                }
            }
        }
        return false;
    }

    private boolean inCode(LiteralStringValueExpr address, String option) {
        MethodCallExpr use = address.findAncestor(MethodCallExpr.class).orElse(null);
        Node owner = Nodes.enclosingCallable(address).orElse(null);
        if (use == null || owner == null || use.getArguments().isEmpty()) {
            return false;
        }
        Expression url = use.getArgument(0);
        if (url != address && !Nodes.isInside(address, url)) {
            return false;
        }
        Optional<Boolean> inline = new QueryConstants().resolve(url).flatMap(text -> optionInUrl(text, option));
        if (inline.isPresent()) {
            return inline.get();
        }
        boolean connection = use.getNameAsString().equals("getConnection") && use.getArguments().size() == 2;
        if (!connection && !URL_SETTERS.contains(use.getNameAsString().toLowerCase(Locale.ROOT))) {
            return false;
        }
        Node target = connection ? JdbcReceivers.origin(use.getArgument(1), owner) : JdbcReceivers.receiver(use, owner);
        if (target == null) {
            return false;
        }
        boolean enabled = false;
        for (MethodCallExpr setter : owner.findAll(MethodCallExpr.class)) {
            if (setter == use || setter.getScope().isEmpty() || Nodes.isInNestedScope(setter, owner)
                    || connection && !Evidence.before(setter, use) || Branches.areExclusive(setter, use)) {
                continue;
            }
            if (!connection && (setter.getNameAsString().equals("getConnection") || setter.getNameAsString().equals("build"))
                    && Evidence.before(use, setter) && JdbcReceivers.receiver(setter, owner) == target) {
                break;
            }
            Optional<Expression> value = propertyValue(setter, option);
            if (value.isPresent() && JdbcReceivers.receiver(setter, owner) == target) {
                enabled = !Branches.isConditionalBefore(setter, use) && enabled(value.get());
            }
        }
        return enabled;
    }

    private Optional<Expression> propertyValue(MethodCallExpr call, String option) {
        if (call.getArguments().size() == 1 && call.getNameAsString().equalsIgnoreCase("set" + option)) {
            return Optional.of(call.getArgument(0));
        }
        if (call.getArguments().size() == 2 && SETTERS.contains(call.getNameAsString())
                && new QueryConstants().resolve(call.getArgument(0)).filter(option::equalsIgnoreCase).isPresent()) {
            return Optional.of(call.getArgument(1));
        }
        return Optional.empty();
    }

    private boolean enabled(Expression value) {
        return ConstantValues.condition(value).orElseGet(() ->
                new QueryConstants().resolve(value).filter(text -> ENABLED.matcher(text).matches()).isPresent());
    }
}
