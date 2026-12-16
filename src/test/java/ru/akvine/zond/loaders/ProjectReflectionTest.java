package ru.akvine.zond.loaders;

import com.github.javaparser.ast.AccessSpecifier;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedFieldDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ProjectReflectionTest {
    @Test
    public void cachesDeclarationsWithinOneProjectAndReturnsIndependentFieldLists() {
        TypeSolver first = new ProjectTypeSolver(List.of()).solver();
        TypeSolver second = new ProjectTypeSolver(List.of()).solver();
        ResolvedReferenceTypeDeclaration system = first.solveType("java.lang.System");
        List<ResolvedFieldDeclaration> fields = system.getAllFields();
        int count = fields.size();
        ResolvedFieldDeclaration out = field(system, "out");
        fields.clear();

        assertThat(first.solveType("java.lang.System")).isSameAs(system);
        assertThat(system.getAllFields()).hasSize(count);
        assertThat(system.getAllFields()).extracting(ResolvedFieldDeclaration::getName).contains("out");
        ResolvedReferenceTypeDeclaration other = second.solveType("java.lang.System");
        assertThat(other).isNotSameAs(system);
        assertThat(field(other, "out")).isNotSameAs(out);
        assertThat(other.getAllFields()).hasSize(count);
        assertThat(first.tryToSolveType(ProjectReflectionTest.class.getName()).isSolved()).isFalse();
    }

    @Test
    public void keepsStaticFieldTypeAndDeclaringClass() {
        TypeSolver solver = new ProjectTypeSolver(List.of()).solver();
        ResolvedReferenceTypeDeclaration system = solver.solveType("java.lang.System");
        ResolvedFieldDeclaration out = field(system, "out");

        assertThat(out.isStatic()).isTrue();
        assertThat(out.accessSpecifier()).isEqualTo(AccessSpecifier.PUBLIC);
        assertThat(out.getType().describe()).isEqualTo("java.io.PrintStream");
        assertThat(out.declaringType()).isEqualTo(system);
        assertThat(system.getAllStaticFields()).extracting(ResolvedFieldDeclaration::getName).contains("out");
        assertThat(system.getAllNonStaticFields()).extracting(ResolvedFieldDeclaration::getName).doesNotContain("out");
    }

    @Test
    public void keepsInheritedFieldOwnerAndExcludesPrivateFieldsOfAncestors() {
        TypeSolver solver = new ProjectTypeSolver(List.of()).solver();
        ResolvedReferenceTypeDeclaration stream = solver.solveType("java.io.DataInputStream");
        ResolvedFieldDeclaration input = field(stream, "in");

        assertThat(input.isStatic()).isFalse();
        assertThat(input.accessSpecifier()).isEqualTo(AccessSpecifier.PROTECTED);
        assertThat(input.declaringType()).isEqualTo(solver.solveType("java.io.FilterInputStream"));
        assertThat(input.getType().describe()).isEqualTo("java.io.InputStream");
        assertThat(stream.getField("in").getType().describe()).isEqualTo("java.io.InputStream");
        assertThat(stream.getDeclaredFields()).extracting(ResolvedFieldDeclaration::getName).doesNotContain("in");
        assertThat(stream.getVisibleFields()).extracting(ResolvedFieldDeclaration::getName).contains("in");
        assertThat(stream.getVisibleFields()).filteredOn(field -> field.accessSpecifier() == AccessSpecifier.PRIVATE)
                .allSatisfy(field -> assertThat(field.declaringType()).isEqualTo(stream));
    }

    @Test
    public void keepsOwnPrivateFieldsVisibleAndSubstitutesGenericsPerUse() {
        TypeSolver solver = new ProjectTypeSolver(List.of()).solver();
        ResolvedReferenceTypeDeclaration reference = solver.solveType("java.util.concurrent.atomic.AtomicReference");
        ResolvedFieldDeclaration value = reference.getDeclaredFields().stream()
                .filter(field -> field.getType().isTypeVariable()).findFirst().orElseThrow();

        assertThat(value.accessSpecifier()).isEqualTo(AccessSpecifier.PRIVATE);
        assertThat(value.isVolatile()).isTrue();
        assertThat(reference.getVisibleFields()).extracting(ResolvedFieldDeclaration::getName).contains(value.getName());
        ReferenceTypeImpl strings = new ReferenceTypeImpl(reference,
                List.of(new ReferenceTypeImpl(solver.solveType("java.lang.String"))));
        ReferenceTypeImpl numbers = new ReferenceTypeImpl(reference,
                List.of(new ReferenceTypeImpl(solver.solveType("java.lang.Integer"))));

        assertThat(strings.getFieldType(value.getName()).orElseThrow().describe()).isEqualTo("java.lang.String");
        assertThat(numbers.getFieldType(value.getName()).orElseThrow().describe()).isEqualTo("java.lang.Integer");
        assertThat(field(reference, value.getName()).getType().isTypeVariable()).isTrue();
    }

    @Test
    public void resolvesNestedTypesByCanonicalName() {
        TypeSolver solver = new ProjectTypeSolver(List.of()).solver();
        ResolvedReferenceTypeDeclaration entry = solver.solveType("java.util.Map.Entry");
        ResolvedReferenceTypeDeclaration implementation = solver.solveType("java.util.AbstractMap.SimpleEntry");

        assertThat(entry.isInterface()).isTrue();
        assertThat(entry.getTypeParameters()).hasSize(2);
        assertThat(implementation.isClass()).isTrue();
        assertThat(implementation.getQualifiedName()).isEqualTo("java.util.AbstractMap.SimpleEntry");
        assertThat(implementation.getTypeParameters()).hasSize(2);
        assertThat(solver.solveType("java.lang.Thread.State").isEnum()).isTrue();
    }

    public ResolvedFieldDeclaration field(ResolvedReferenceTypeDeclaration owner, String name) {
        return owner.getAllFields().stream().filter(field -> field.getName().equals(name)).findFirst().orElseThrow();
    }
}
