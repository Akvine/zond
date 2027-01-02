package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.asm.AnnotationVisitor;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Один набор контрактов на разрешённый classpath модуля и области видимости исходников. */
public final class LibraryApi {
    private static final Pattern VERSION = Pattern.compile("[0-9][0-9a-zA-Z.+_-]{0,62}");
    private static final Pattern ARCHIVE = Pattern.compile(".+?-(\\d+\\.\\d+(?:\\.\\d+)*(?:[-.][A-Za-z][A-Za-z0-9.-]*)?)\\.jar");
    private static final Set<String> JAVA_LANG = Set.of("Override", "Deprecated", "SafeVarargs",
            "SuppressWarnings", "FunctionalInterface");
    private final Function<String, Optional<Path>> libraryForClass;
    private final ClassFiles.Pool archives;
    private final Map<Path, Optional<String>> versions = new ConcurrentHashMap<>();
    private final Map<Path, Optional<String>> declared = new ConcurrentHashMap<>();
    private final Map<String, Optional<Annotation>> annotations = new ConcurrentHashMap<>();

    public LibraryApi(Function<String, Optional<Path>> libraryForClass, ClassFiles.Pool archives) {
        this.libraryForClass = libraryForClass;
        this.archives = archives;
    }

    public record Annotation(String name, Optional<String> version, Set<String> members, Set<String> required,
                             Map<String, Long> integerDefaults) {
        public Annotation {
            members = Set.copyOf(members);
            required = Set.copyOf(required);
            integerDefaults = Map.copyOf(integerDefaults);
        }
    }

    public Optional<String> version(String owner) {
        return libraryForClass.apply(owner).flatMap(path -> versions.computeIfAbsent(path, this::versionOf));
    }

    /** Для версионной семантики используем только манифест фактически выбранной зависимости. */
    public Optional<String> declaredVersion(String owner) {
        return libraryForClass.apply(owner).flatMap(path -> declared.computeIfAbsent(path, this::readManifest));
    }

    public Optional<String> readManifest(Path path) {
        try (ClassFiles source = archives.open(path)) {
            byte[] data = source.manifest();
            if (data != null) {
                Attributes attributes = new Manifest(new ByteArrayInputStream(data)).getMainAttributes();
                for (String key : List.of("Implementation-Version", "Bundle-Version")) {
                    String value = attributes.getValue(key);
                    if (value != null && VERSION.matcher(value).matches()) {
                        return Optional.of(value);
                    }
                }
            }
        } catch (RuntimeException | IOException ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /** Имя файла может служить только подсказкой в тексте отчёта. */
    public Optional<String> versionOf(Path path) {
        Optional<String> actual = declared.computeIfAbsent(path, this::readManifest);
        if (actual.isPresent()) {
            return actual;
        }
        Matcher file = ARCHIVE.matcher(path.getFileName().toString());
        return file.matches() && VERSION.matcher(file.group(1)).matches() ? Optional.of(file.group(1)) : Optional.empty();
    }

    public Optional<Annotation> resolve(AnnotationExpr usage) {
        CompilationUnit unit = usage.findCompilationUnit().orElse(null);
        if (unit == null || ProjectDeclarations.of(usage).annotation(usage).isPresent()) {
            return Optional.empty();
        }
        String name = usage.getNameAsString();
        int dot = name.indexOf('.');
        if (dot > 0 && Character.isLowerCase(name.charAt(0))) {
            return annotation(name);
        }
        TypeImports imports = TypeImports.of(unit);
        String outer = dot < 0 ? name : name.substring(0, dot);
        String explicit = null;
        for (String imported : imports.explicit()) {
            if (imported.endsWith("." + outer)) {
                if (explicit != null) {
                    return Optional.empty();
                }
                explicit = imported + name.substring(outer.length());
            }
        }
        if (explicit != null) {
            return annotation(explicit);
        }
        if (JAVA_LANG.contains(name)) {
            return Optional.empty();
        }
        if (!imports.packageName().isEmpty()) {
            Optional<Annotation> local = annotation(imports.packageName() + "." + name);
            if (local.isPresent()) {
                return local;
            }
        }
        Annotation result = null;
        for (String prefix : imports.wildcards()) {
            Optional<Annotation> candidate = annotation(prefix + "." + name);
            if (candidate.isPresent()) {
                if (result != null) {
                    return Optional.empty();
                }
                result = candidate.get();
            }
        }
        return Optional.ofNullable(result);
    }

    public Optional<Annotation> annotation(String name) {
        Optional<Path> jar = libraryForClass.apply(name);
        if (jar.isEmpty()) {
            return Optional.empty();
        }
        return annotations.computeIfAbsent(name, key -> read(jar.get(), key));
    }

    public Optional<Annotation> read(Path jar, String name) {
        try (ClassFiles source = archives.open(jar)) {
            String entry = name.replace('.', '/') + ".class";
            while (!source.contains(entry)) {
                int boundary = entry.lastIndexOf('/');
                if (boundary < 0) {
                    return Optional.empty();
                }
                entry = entry.substring(0, boundary) + "$" + entry.substring(boundary + 1);
            }
            if (source.versioned(entry)) {
                return Optional.empty();
            }
            byte[] bytes = source.read(entry, 2_000_000);
            if (bytes == null) {
                return Optional.empty();
            }
            ClassReader reader = new ClassReader(bytes);
            if ((reader.getAccess() & Opcodes.ACC_ANNOTATION) == 0 || !entry.equals(reader.getClassName() + ".class")) {
                return Optional.empty();
            }
            Members members = new Members();
            reader.accept(members, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return Optional.of(new Annotation(name, versions.computeIfAbsent(jar, this::versionOf),
                    members.all, members.required, members.defaults));
        } catch (IOException | RuntimeException | StackOverflowError unavailable) {
            return Optional.empty();
        }
    }

    public static final class Members extends ClassVisitor {
        private final Set<String> all = new HashSet<>();
        private final Set<String> required = new HashSet<>();
        private final Map<String, Long> defaults = new HashMap<>();

        public Members() {
            super(Opcodes.ASM9);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            if ((access & Opcodes.ACC_ABSTRACT) == 0 || !descriptor.startsWith("()")) {
                return null;
            }
            all.add(name);
            required.add(name);
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotationDefault() {
                    required.remove(name);
                    return new AnnotationVisitor(Opcodes.ASM9) {
                        @Override
                        public void visit(String attribute, Object value) {
                            if (value instanceof Integer || value instanceof Long) {
                                defaults.put(name, ((Number) value).longValue());
                            }
                        }
                    };
                }
            };
        }
    }
}
