package ru.akvine.zond.rules.support.deployment;

import java.util.OptionalInt;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Версия платформы из известных схем именования образов JDK и JRE. */
public final class JavaRuntimeImage {
    // Образы с JVM, у которых версия Java стоит в начале тега: openjdk:11-jre, eclipse-temurin:17.0.9_9-jre-alpine
    private static final Pattern JAVA_IMAGE = Pattern.compile(
            "(?i)(^|/)(openjdk|eclipse-temurin|amazoncorretto|adoptopenjdk|ibm-semeru-runtimes|sapmachine"
                    + "|liberica-openjdk[\\w-]*|liberica-openjre[\\w-]*|zulu-openjdk[\\w-]*|jdk|jre|graalvm-community"
                    + "|graalvm-ce|jdk-community)$");
    // 11, 11-jre, 17.0.9_9-jre, 8u312-jdk, 1.8.0; тег вида jdk-21 или 21.0.2-jdk
    private static final Pattern TAG_VERSION =
            Pattern.compile("^(?:jdk-?|jre-?|java-?)?(1\\.)?(\\d{1,2})(?=$|[.\\-_u+])");
    // gcr.io/distroless/java17-debian12
    private static final Pattern NAME_VERSION = Pattern.compile("(?i)(^|/)java(\\d{1,2})(-|$)");

    private JavaRuntimeImage() {
    }

    public static OptionalInt version(String image) {
        int digest = image.indexOf('@');
        String plain = digest < 0 ? image : image.substring(0, digest);
        int colon = plain.lastIndexOf(':');
        boolean tagged = colon > plain.lastIndexOf('/');
        String name = tagged ? plain.substring(0, colon) : plain;
        Matcher inName = NAME_VERSION.matcher(name);
        if (inName.find()) {
            return OptionalInt.of(Integer.parseInt(inName.group(2)));
        }
        if (!tagged || !JAVA_IMAGE.matcher(name).find()) {
            return OptionalInt.empty();
        }
        Matcher inTag = TAG_VERSION.matcher(plain.substring(colon + 1));
        return inTag.find() ? OptionalInt.of(Integer.parseInt(inTag.group(2))) : OptionalInt.empty();
    }
}
