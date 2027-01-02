package ru.akvine.zond.models;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import ru.akvine.zond.enums.Confidence;

import java.util.EnumSet;
import java.util.Set;

/** Признаки для разметки. Не удерживает узлы дерева и содержимое исходного кода. */
public record FindingContext(Framework framework, Completeness completeness, Confidence beforeCalibration) {
    public static final FindingContext DEFAULT = new FindingContext(Framework.UNKNOWN, Completeness.COMPLETE, null);

    public FindingContext(Framework framework, Completeness completeness) {
        this(framework, completeness, null);
    }

    public enum Completeness {
        COMPLETE,
        MISSING_INPUTS,
        LIMITED
    }

    public enum Framework {
        UNKNOWN, JAVA, SPRING, SPRING_DATA, JPA, HIBERNATE, JDBC, JACKSON, GSON, REACTOR, JUNIT, MIXED;

        public static Framework namespace(String name) {
            if (name.startsWith("org.springframework.data.")) {
                return SPRING_DATA;
            }
            if (name.startsWith("org.springframework.jdbc.") || name.startsWith("java.sql.")
                    || name.startsWith("javax.sql.")) {
                return JDBC;
            }
            if (name.startsWith("org.springframework.")) {
                return SPRING;
            }
            if (name.startsWith("jakarta.persistence.") || name.startsWith("javax.persistence.")) {
                return JPA;
            }
            if (name.startsWith("org.hibernate.") && !name.startsWith("org.hibernate.validator.")) {
                return HIBERNATE;
            }
            if (name.startsWith("com.fasterxml.jackson.") || name.startsWith("tools.jackson.")) {
                return JACKSON;
            }
            if (name.startsWith("com.google.gson.")) {
                return GSON;
            }
            if (name.startsWith("reactor.core.")) {
                return REACTOR;
            }
            if (name.startsWith("org.junit.") || name.startsWith("junit.framework.")) {
                return JUNIT;
            }
            return UNKNOWN;
        }

        /** Учитываем объявления и импорты файла, а не случайные зависимости из общего classpath. */
        public static Framework of(CompilationUnit unit) {
            Set<Framework> markers = EnumSet.noneOf(Framework.class);
            unit.getPackageDeclaration().ifPresent(pkg -> markers.add(namespace(pkg.getNameAsString() + ".")));
            for (ImportDeclaration item : unit.getImports()) {
                markers.add(namespace(item.getNameAsString() + "."));
            }
            markers.remove(UNKNOWN);
            if (markers.isEmpty()) {
                return JAVA;
            }
            if (markers.size() > 1) {
                markers.remove(JUNIT);
            }
            if (markers.size() > 1) {
                markers.remove(SPRING);
            }
            if (markers.contains(HIBERNATE)) {
                markers.remove(JPA);
            }
            if (markers.contains(HIBERNATE) || markers.contains(JPA)) {
                markers.remove(SPRING_DATA);
            }
            return markers.size() == 1 ? markers.iterator().next() : MIXED;
        }
    }

    public FindingContext calibrated(Confidence initial) {
        return new FindingContext(framework, completeness, initial);
    }
}
