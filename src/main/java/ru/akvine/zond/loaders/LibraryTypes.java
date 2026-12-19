package ru.akvine.zond.loaders;

import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistFactory;
import javassist.ClassPath;
import javassist.ClassPool;
import javassist.NotFoundException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Индекс имён одного JAR общий для всех модулей. Описание типа создаётся с решателем вызывающего модуля. */
public final class LibraryTypes implements TypeSolver {
    public static final class Index implements ClassPath {
        private static final int MAX_CLASS_SIZE = 8 * 1024 * 1024;
        private final Path file;
        private final Map<String, String> binaries = new HashMap<>();
        private ClassPool pool;

        public Index(Path file) throws IOException {
            this.file = file;
            try (JarFile jar = new JarFile(file.toFile(), false)) {
                jar.stream().map(JarEntry::getName)
                        .filter(name -> name.endsWith(".class") && !name.startsWith("META-INF/"))
                        .map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
                        .forEach(name -> binaries.put(name.replace('$', '.'), name));
            }
        }

        // Стандартный JarClassPath открывает URL с кешированием, удерживая дескриптор файла до конца JVM.
        // Здесь индекс хранит только имена, а каждый запрос получает собственный снимок байткода.
        @Override
        public InputStream openClassfile(String name) throws NotFoundException {
            String entryName = name.replace('.', '/') + ".class";
            try (JarFile jar = new JarFile(file.toFile(), false)) {
                JarEntry entry = jar.getJarEntry(entryName);
                if (entry == null || entry.getSize() < 0 || entry.getSize() > MAX_CLASS_SIZE) {
                    return null;
                }
                try (InputStream input = jar.getInputStream(entry)) {
                    byte[] content = input.readNBytes((int) entry.getSize());
                    return new ByteArrayInputStream(content);
                }
            } catch (IOException error) {
                throw new NotFoundException(name, error);
            }
        }

        @Override
        public URL find(String name) {
            if (!name.equals(binaries.get(name.replace('$', '.')))) {
                return null;
            }
            try {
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
            return JavassistFactory.toTypeDeclaration(pool.get(binary), module);
        }
    }

    private final List<Index> libraries;
    private TypeSolver parent;

    public LibraryTypes(List<Index> libraries) {
        this.libraries = List.copyOf(libraries);
    }

    public Optional<Path> jarForClass(String name) {
        String canonical = name.replace('$', '.');
        for (Index library : libraries) {
            if (library.binaries.containsKey(canonical)) {
                return Optional.of(library.file);
            }
        }
        return Optional.empty();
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
        for (Index library : libraries) {
            String binary = library.binaries.get(name);
            if (binary != null) {
                try {
                    return SymbolReference.solved(library.resolve(binary, getRoot()));
                } catch (NotFoundException ignored) {
                    return SymbolReference.unsolved();
                }
            }
        }
        return SymbolReference.unsolved();
    }
}
