package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.resolution.Navigator;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Классы одного корня исходников (src/main/java и подобного). Ищет их так же, как JavaParserTypeSolver:
 * для имени a.b.C - файл a/b/C.java, затем остальные файлы каталога a/b, затем то же для a.b как файла
 * с вложенным классом C, и так до самого корня.
 * <p>
 * Отличие в том, откуда известно, какие файлы есть. JavaParserTypeSolver на каждое новое имя заново проверяет
 * на диске файл и каталог для каждой его части, и так в каждом корне. Имена при разрешении перебираются
 * вариантами (пакет файла, импорты со звездочкой, java.lang), а корней в многомодульном проекте десятки: это
 * миллионы обращений к диску, и сканирование большого проекта не заканчивается. Здесь содержимое каталога
 * читается один раз (см. {@link SourceTree}).
 * <p>
 * Найденное не запоминается: это делает общий решатель, в который входит этот, - сюда каждое имя приходит один раз.
 */
final class SourceRootTypeSolver implements TypeSolver {
    private static final String PACKAGE_SEPARATOR = "\\.";
    private static final String NESTED_SEPARATOR = ".";

    private final Path root;
    private final SourceTree tree;
    private TypeSolver parent;

    public SourceRootTypeSolver(Path root, SourceTree tree) {
        this.root = root;
        this.tree = tree;
    }

    @Override
    public TypeSolver getParent() {
        return parent;
    }

    @Override
    public void setParent(TypeSolver parent) {
        Objects.requireNonNull(parent);
        if (this.parent != null) {
            throw new IllegalStateException("У решателя уже есть родитель");
        }
        if (parent == this) {
            throw new IllegalStateException("Решатель не может быть родителем сам себе");
        }
        this.parent = parent;
    }

    @Override
    public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
        String[] parts = name.split(PACKAGE_SEPARATOR);
        List<Path> directories = tree.directories(root, parts);
        for (int index = Math.min(directories.size(), parts.length) - 1; index >= 0; index--) {
            Optional<TypeDeclaration<?>> found = findInDirectory(directories.get(index), parts, index);
            if (found.isPresent()) {
                return SymbolReference.solved(JavaParserFacade.get(this).getTypeDeclaration(found.get()));
            }
        }
        return SymbolReference.unsolved();
    }

    public Optional<TypeDeclaration<?>> findInDirectory(Path directory, String[] parts, int outerIndex) {
        String outer = parts[outerIndex];
        Optional<CompilationUnit> direct = tree.javaFile(directory, outer).flatMap(tree::unit);
        // При точном совпадении файла остальные исходники каталога можно не загружать.
        if (direct.isPresent()) {
            Optional<TypeDeclaration<?>> type = Navigator.findType(direct.get(), relativeName(parts, outerIndex));
            if (type.isPresent()) {
                return type;
            }
        }
        for (CompilationUnit candidate : tree.unitsDeclaring(directory, outer)) {
            if (candidate == direct.orElse(null)) {
                continue;
            }
            Optional<TypeDeclaration<?>> type = Navigator.findType(candidate, relativeName(parts, outerIndex));
            if (type.isPresent()) {
                return type;
            }
        }
        return Optional.empty();
    }

    public static String relativeName(String[] parts, int outerIndex) {
        if (outerIndex == parts.length - 1) {
            return parts[outerIndex];
        }
        return String.join(NESTED_SEPARATOR, Arrays.copyOfRange(parts, outerIndex, parts.length));
    }

    @Override
    public String toString() {
        return "SourceRootTypeSolver{root=" + root + "}";
    }
}
