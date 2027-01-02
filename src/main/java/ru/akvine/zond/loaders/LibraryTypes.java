package ru.akvine.zond.loaders;

import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistFactory;
import javassist.ClassPath;
import javassist.ClassPool;
import javassist.CtClass;
import javassist.NotFoundException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Индекс имён одного JAR или каталога общий для всех модулей. Описание типа создаётся с решателем вызывающего модуля. */
public final class LibraryTypes implements TypeSolver {
    public static final class Index implements ClassPath {
        private static final int MAX_CLASS_SIZE = 8 * 1024 * 1024;
        // Для обычных классов полное имя совпадает с запросом. Хранить его вместе с префиксом пакета незачем.
        private static final String USE_QUERY_NAME = "";
        private final Path file;
        private final ClassFiles.Pool archives = ParserSession.archives();
        private final boolean directory;
        private final Optional<SpringPropertyMetadata.Archive> springMetadata;
        private final Map<String, Map<String, String>> byOwner;
        private ClassPool pool;

        public Index(Path file) throws IOException {
            this.file = file;
            directory = Files.isDirectory(file);
            Map<String, Map<String, String>> classes = new HashMap<>();
            try (ClassFiles input = new ClassFiles(file)) {
                input.forEachClass(name -> indexEntry(classes, name));
                springMetadata = input.hasSpringMetadata()
                        ? Optional.of(new SpringPropertyMetadata.Archive(file, archives)) : Optional.empty();
            }
            classes.replaceAll((owner, names) -> Map.copyOf(names));
            byOwner = Map.copyOf(classes);
        }

        public Optional<SpringPropertyMetadata.Archive> springMetadata() {
            return springMetadata;
        }

        private static void indexEntry(Map<String, Map<String, String>> classes, String entry) {
            int end = entry.length() - ".class".length();
            int packageEnd = Math.max(entry.lastIndexOf('/'), entry.lastIndexOf('.', end - 1));
            int nested = entry.lastIndexOf('$');
            int start = Math.max(nested, packageEnd) + 1;
            String owner = entry.substring(0, start).replace('/', '.').replace('$', '.');
            String simple = entry.substring(start, end);
            String binary = nested < 0 ? USE_QUERY_NAME : entry.substring(0, end).replace('/', '.');
            classes.computeIfAbsent(owner, key -> new HashMap<>(4)).put(simple, binary);
        }

        private String binaryName(String owner, String simple, String canonical) {
            Map<String, String> names = byOwner.get(owner);
            if (names == null) {
                return null;
            }
            String binary = names.get(simple);
            return USE_QUERY_NAME.equals(binary) ? canonical : binary;
        }

        // Стандартный JarClassPath открывает URL с кешированием, удерживая дескриптор файла до конца JVM.
        // Здесь индекс хранит только имена, а каждый запрос получает собственный снимок байткода.
        @Override
        public InputStream openClassfile(String name) throws NotFoundException {
            String entryName = name.replace('.', '/') + ".class";
            try (ClassFiles source = archives.open(file)) {
                byte[] content = source.read(entryName, MAX_CLASS_SIZE);
                return content == null ? null : new ByteArrayInputStream(content);
            } catch (IOException error) {
                throw new NotFoundException(name, error);
            }
        }

        @Override
        public URL find(String name) {
            String canonical = name.replace('$', '.');
            int start = canonical.lastIndexOf('.') + 1;
            String binary = binaryName(canonical.substring(0, start), canonical.substring(start), canonical);
            if (!name.equals(binary)) {
                return null;
            }
            try {
                if (directory) {
                    return file.resolve(name.replace('.', '/') + ".class").toUri().toURL();
                }
                return URI.create("jar:" + file.toUri().toASCIIString() + "!/" + name.replace('.', '/') + ".class")
                        .toURL();
            } catch (IOException | IllegalArgumentException error) {
                return null;
            }
        }

        public synchronized ResolvedReferenceTypeDeclaration resolve(String binary, TypeSolver module)
                throws NotFoundException {
            if (pool == null) {
                ClassPool library = new ClassPool(false);
                library.appendClassPath(this);
                pool = library;
            }
            CtClass declaration = pool.get(binary);
            if (declaration.isInterface() && !declaration.isAnnotation()) {
                return new LibraryInterface(declaration, module);
            }
            if (!declaration.isInterface() && !declaration.isEnum() && !declaration.isAnnotation()
                    && declaration.getAttribute("Record") == null) {
                return new LibraryClass(declaration, module);
            }
            return JavassistFactory.toTypeDeclaration(declaration, module);
        }
    }

    // Префикс включает пакет и все внешние классы. Для разделённых пакетов важен порядок classpath.
    private final Map<String, List<Index>> librariesByOwner;
    private TypeSolver parent;

    public LibraryTypes(List<Index> libraries) {
        Map<String, List<Index>> owners = new HashMap<>();
        Map<String, List<Index>> shared = new HashMap<>();
        for (Index library : libraries) {
            // Один список на весь JAR. Отдельные списки нужны только при совпадении префиксов.
            List<Index> single = List.of(library);
            for (String owner : library.byOwner.keySet()) {
                List<Index> first = owners.putIfAbsent(owner, single);
                if (first != null) {
                    shared.computeIfAbsent(owner, key -> new ArrayList<>(first)).add(library);
                }
            }
        }
        shared.forEach((owner, indexes) -> owners.put(owner, List.copyOf(indexes)));
        librariesByOwner = Map.copyOf(owners);
    }

    public Optional<Path> jarForClass(String name) {
        ClassEntry entry = lookup(name.replace('$', '.'));
        return entry == null ? Optional.empty() : Optional.of(entry.library().file);
    }

    private ClassEntry lookup(String canonical) {
        if (librariesByOwner.isEmpty()) {
            return null;
        }
        int start = canonical.lastIndexOf('.') + 1;
        String owner = canonical.substring(0, start);
        List<Index> candidates = librariesByOwner.get(owner);
        if (candidates == null) {
            return null;
        }
        String simple = canonical.substring(start);
        for (Index library : candidates) {
            String binary = library.binaryName(owner, simple, canonical);
            if (binary != null) {
                return new ClassEntry(library, binary);
            }
        }
        return null;
    }

    public record ClassEntry(Index library, String binary) {
    }

    @Override
    public TypeSolver getParent() {
        return parent;
    }

    @Override
    public void setParent(TypeSolver parent) {
        if (this.parent != null || parent == this) {
            throw new IllegalStateException("У индекса библиотек уже есть решатель");
        }
        this.parent = Objects.requireNonNull(parent);
    }

    @Override
    public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
        ClassEntry entry = lookup(name);
        if (entry == null) {
            return SymbolReference.unsolved();
        }
        try {
            return SymbolReference.solved(entry.library().resolve(entry.binary(), getRoot()));
        } catch (NotFoundException ignored) {
            return SymbolReference.unsolved();
        }
    }
}
