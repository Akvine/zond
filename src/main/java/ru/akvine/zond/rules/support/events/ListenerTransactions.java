package ru.akvine.zond.rules.support.events;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.files.SpringVersions;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Разные поколения RestrictedTransactionalEventListenerFactory проверяют разные аннотации и фазы. */
public enum ListenerTransactions {
    UNKNOWN, LEGACY, METHOD_ONLY, INCLUDING_TYPE, INCLUDING_TYPE_UNCERTAIN_PHASE, AFTER_COMPLETION_ONLY;

    private static final Pattern RELEASE = Pattern.compile("^(\\d{1,5})\\.(\\d{1,5})\\.(\\d{1,6})(?:\\.RELEASE)?$");
    private static final Set<String> TX = Set.of("spring-tx", "spring-framework-bom");

    public static ListenerTransactions of(ScanContext context) {
        return context.indexes().module(ListenerTransactions.class, () -> detect(context));
    }

    public boolean restricted(boolean onClass, boolean beforeCommit) {
        if (this == UNKNOWN || this == LEGACY || onClass && this == METHOD_ONLY) {
            return false;
        }
        return !beforeCommit || this != AFTER_COMPLETION_ONLY && this != INCLUDING_TYPE_UNCERTAIN_PHASE;
    }

    private static ListenerTransactions detect(ScanContext context) {
        Set<ListenerTransactions> declared = new HashSet<>();
        for (TextFile file : context.textFiles()) {
            for (BuildFiles.Dependency input : BuildFiles.dependencies(file, context)) {
                if (input.group().equals("org.springframework") && TX.contains(input.artifact())
                        && !input.isTestOnly() && !input.version().isBlank()) {
                    declared.add(framework(input.version()));
                }
            }
        }
        if (declared.isEmpty()) {
            SpringVersions.module(context).forEach(item -> declared.add(boot(item.version())));
        }
        return declared.size() == 1 ? declared.iterator().next() : UNKNOWN;
    }

    private static ListenerTransactions framework(String version) {
        Matcher match = RELEASE.matcher(version);
        if (!match.matches()) {
            return UNKNOWN;
        }
        SpringVersions.Version release = new SpringVersions.Version(Integer.parseInt(match.group(1)),
                Integer.parseInt(match.group(2)), Integer.parseInt(match.group(3)));
        if (release.isAtLeast(6, 2, 10)) {
            return AFTER_COMPLETION_ONLY;
        }
        if (release.isAtLeast(6, 2, 0)) {
            return INCLUDING_TYPE;
        }
        return release.isAtLeast(6, 1, 0) ? METHOD_ONLY : LEGACY;
    }

    private static ListenerTransactions boot(SpringVersions.Version version) {
        if (version.isAtLeast(4, 0, 0)) {
            return AFTER_COMPLETION_ONLY;
        }
        if (version.isAtLeast(3, 4, 0)) {
            return INCLUDING_TYPE_UNCERTAIN_PHASE;
        }
        return version.isAtLeast(3, 2, 0) ? METHOD_ONLY : LEGACY;
    }
}
