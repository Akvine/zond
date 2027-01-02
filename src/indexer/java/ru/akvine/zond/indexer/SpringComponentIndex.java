package ru.akvine.zond.indexer;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.core.type.classreading.SimpleMetadataReaderFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.SortedSet;
import java.util.TreeSet;

/** Читает метаданные скомпилированных классов без запуска Spring и без вычисления условий активного профиля. */
public final class SpringComponentIndex {
    private static final String STEREOTYPE = Component.class.getName();

    private SpringComponentIndex() {
    }

    public static void main(String[] args) throws IOException {
        write(Path.of(args[0]), "ru.akvine.zond");
    }

    public static void write(Path destination, String packageName) throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        SimpleMetadataReaderFactory metadata = new SimpleMetadataReaderFactory(resolver);
        String pattern = "classpath*:" + packageName.replace('.', '/') + "/**/*.class";
        SortedSet<String> components = new TreeSet<>();
        for (Resource resource : resolver.getResources(pattern)) {
            AnnotationMetadata type = metadata.getMetadataReader(resource).getAnnotationMetadata();
            if (type.isIndependent() && !type.isAnnotation() && type.isAnnotated(STEREOTYPE)) {
                components.add(propertyName(type.getClassName()) + "=" + STEREOTYPE);
            }
        }
        if (components.isEmpty()) {
            throw new IllegalStateException("Нет компонентов Spring в пакете " + packageName);
        }
        Files.createDirectories(destination.toAbsolutePath().getParent());
        Files.writeString(destination, String.join("\n", components) + "\n", StandardCharsets.US_ASCII);
    }

    /** Properties.load(InputStream) трактует байты как ISO-8859-1. Сохраняем имена классов без потерь. */
    private static String propertyName(String name) {
        StringBuilder escaped = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char symbol = name.charAt(i);
            if (symbol > 127) {
                escaped.append("\\u%04x".formatted((int) symbol));
            } else {
                escaped.append(symbol);
            }
        }
        return escaped.toString();
    }
}
