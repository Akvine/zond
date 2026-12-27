package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.web.CorsValues.Origins;

import java.util.List;
import java.util.Set;

/** Состояние одной регистрации. Различает произвольный шаблон и недопустимое сочетание * с разрешениями. */
public final class CorsPolicy {
    private Origins origins;
    private Origins patterns;
    private Boolean credentials;
    private Boolean privateNetwork;
    private Node originSite;
    private Node patternSite;
    private Node flagSite;

    public CorsPolicy(boolean initialStateKnown) {
        this.origins = initialStateKnown ? Origins.UNSET : Origins.UNKNOWN;
        this.patterns = initialStateKnown ? Origins.UNSET : Origins.UNKNOWN;
    }

    public void defaults(Node site) {
        if (origins == Origins.UNSET && patterns == Origins.UNSET) {
            origins = Origins.DEFAULT;
            originSite = site;
        }
    }

    public void annotation(AnnotationExpr annotation) {
        List<Expression> sites = AnnotationValues.expressions(annotation, Set.of("value", "origins"));
        List<Expression> masks = AnnotationValues.expressions(annotation, Set.of("originPatterns"));
        if (!sites.isEmpty()) {
            addOrigins(annotation, CorsValues.origins(sites, null));
        }
        if (!masks.isEmpty()) {
            addPatterns(annotation, CorsValues.origins(masks, null));
        }
        for (Expression flag : AnnotationValues.expressions(annotation, Set.of("allowCredentials"))) {
            credentials = CorsValues.flag(flag, null);
            flagSite = annotation;
        }
        for (Expression flag : AnnotationValues.expressions(annotation, Set.of("allowPrivateNetwork"))) {
            privateNetwork = CorsValues.flag(flag, null);
            flagSite = annotation;
        }
    }

    public void apply(MethodCallExpr call, ResponsePath path) {
        List<Expression> args = call.getArguments();
        switch (call.getNameAsString()) {
            case "applyPermitDefaultValues", "addMapping" -> defaults(call);
            case "allowedOrigins", "setAllowedOrigins" -> {
                origins = CorsValues.origins(args, path);
                originSite = call;
            }
            case "allowedOriginPatterns", "setAllowedOriginPatterns" -> {
                patterns = CorsValues.origins(args, path);
                patternSite = call;
                removeDefault(patterns);
            }
            case "addAllowedOrigin" -> addOrigins(call, CorsValues.origins(args, path));
            case "addAllowedOriginPattern" -> addPatterns(call, CorsValues.origins(args, path));
            case "allowCredentials", "setAllowCredentials" -> {
                credentials = args.size() == 1 ? CorsValues.flag(args.getFirst(), path) : null;
                flagSite = call;
            }
            case "allowPrivateNetwork", "setAllowPrivateNetwork" -> {
                privateNetwork = args.size() == 1 ? CorsValues.flag(args.getFirst(), path) : null;
                flagSite = call;
            }
            case "combine" -> {
                origins = Origins.UNKNOWN;
                patterns = Origins.UNKNOWN;
                credentials = null;
                privateNetwork = null;
            }
            default -> {
                // Настройки заголовков и разрешённых методов не изменяют список источников.
            }
        }
    }

    private void addOrigins(Node site, Origins next) {
        if (next.all() && !origins.all()) {
            originSite = site;
        }
        origins = origins.plus(next);
    }

    private void addPatterns(Node site, Origins next) {
        if (next.all() && !patterns.all()) {
            patternSite = site;
        }
        patterns = patterns.plus(next);
        removeDefault(next);
    }

    private void removeDefault(Origins next) {
        if (origins == Origins.DEFAULT && next != Origins.EMPTY && next != Origins.UNSET) {
            origins = next == Origins.UNKNOWN ? Origins.UNKNOWN : Origins.UNSET;
        }
    }

    public CorsPolicies.Finding finding() {
        boolean withCredentials = Boolean.TRUE.equals(credentials);
        boolean network = Boolean.TRUE.equals(privateNetwork);
        if (origins.all() && (withCredentials || network)) {
            String flag = withCredentials ? "allowCredentials" : "allowPrivateNetwork";
            return new CorsPolicies.Finding(flagSite != null ? flagSite : originSite, true, withCredentials,
                    "Spring отклоняет сочетание allowedOrigins = * и " + flag
                            + " = true. Укажите список доверенных источников или отключите это разрешение.");
        }
        if (!origins.all() && !patterns.all()) {
            return null;
        }
        String advice = withCredentials
                ? "Для любого источника разрешены запросы с учётными данными. Ограничьте шаблоны доверенными адресами."
                : "Разрешены запросы с любого сайта. Проверьте, что ресурс предназначен для публичного доступа.";
        return new CorsPolicies.Finding(origins.all() ? originSite : patternSite, false, withCredentials, advice);
    }
}
