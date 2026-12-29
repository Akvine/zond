package ru.akvine.zond.loaders;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.NameExpr;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ProjectDeclarationsIndexTest {
    @Test
    public void preservesImportPriorityAndRejectsUnrelatedNames() {
        CompilationUnit nearby = parse("package local; class Account {}");
        CompilationUnit first = parse("package one; class Account {}");
        CompilationUnit second = parse("package two; class Account {}");
        CompilationUnit same = parse("package local; import two.Account; class Account {}");
        CompilationUnit explicit = parse("package local; import one.*; import two.Account; class Use {}");
        CompilationUnit wildcard = parse("package other; import one.*; class Use {}");
        CompilationUnit local = parse("package local; import one.*; class Use {}");
        CompilationUnit hidden = parse("package other; import static one.Account.*; class Use {}");
        ProjectDeclarations declarations = ProjectDeclarations.of(List.of(
                nearby, first, second, same, explicit, wildcard, local, hidden));

        assertThat(declarations.find("Account", same)).containsSame(same.getType(0));
        assertThat(declarations.find("Account", explicit)).containsSame(second.getType(0));
        assertThat(declarations.find("Account", local)).containsSame(nearby.getType(0));
        assertThat(declarations.find("Account", wildcard)).containsSame(first.getType(0));
        assertThat(declarations.find("Account", hidden)).isEmpty();
        assertThat(declarations.find("one.Account", explicit)).containsSame(first.getType(0));
        assertThat(declarations.find("unknown.Account", same)).isEmpty();
        assertThat(declarations.find("one.Account", new NameExpr("detached"))).isEmpty();
    }

    @Test
    public void resolvesImportedOuterTypeAndExplicitlyImportedInnerType() {
        CompilationUnit outer = parse("package p; class Outer { class Inner { class Deep {} } }");
        CompilationUnit imported = parse("package consumer; import p.Outer; class Use {}");
        CompilationUnit nested = parse("package consumer; import p.Outer.Inner; class Use {}");
        ProjectDeclarations declarations = ProjectDeclarations.of(List.of(outer, imported, nested));

        assertThat(declarations.find("Outer.Inner.Deep", imported))
                .isEqualTo(declarations.find("p.Outer.Inner.Deep", nested)).isPresent();
        assertThat(declarations.find("Inner.Deep", nested)).isPresent();
        assertThat(declarations.find("Inner", imported)).isEmpty();
        assertThat(declarations.find("Inner", nested)).isPresent();
        assertThat(declarations.find("Outer.Inner.Deep", nested)).isEmpty();
    }

    @Test
    public void cachesImmutableImportsOnlyForTheOwningTree() {
        CompilationUnit unit = parse("package p; import z.A; import a.Z; import z.*; import a.*; import static x.C.a; class C {}");
        ProjectDeclarations.of(List.of(unit));
        TypeImports imports = TypeImports.of(unit);
        assertThat(imports).isSameAs(TypeImports.of(unit));
        assertThat(imports.packageName()).isEqualTo("p");
        assertThat(imports.explicit()).containsExactly("z.A", "a.Z");
        assertThat(imports.wildcards()).containsExactly("z", "a");
        assertThatThrownBy(() -> imports.explicit().add("x.C")).isInstanceOf(UnsupportedOperationException.class);
        CompilationUnit separate = parse("import another.Z; class C {}");
        assertThat(TypeImports.of(separate)).isEqualTo(new TypeImports("", Set.of("another.Z"), Set.of()));
    }

    @Test
    public void declarationAndSubtypeIndexesShareTheSameTypesInSourceOrder() {
        CompilationUnit first = parse("interface Service {} class B implements Service { class C implements Service {} }");
        CompilationUnit second = parse("class A implements Service {}");
        List<ProjectDeclarations.Declaration> types = ProjectDeclarations.collect(List.of(first, second));
        ProjectDeclarations declarations = ProjectDeclarations.ofDeclarations(types);
        ProjectSubtypes subtypes = ProjectSubtypes.ofDeclarations(types);
        assertThat(subtypes.directSubtypes("Service")).extracting(type -> type.getNameAsString())
                .containsExactly("B", "C", "A");
        assertThat(declarations.find("B.C", first)).containsSame(subtypes.directSubtypes("Service").get(1));
    }

    @Test
    public void equalQualifiedNamesFollowTheModuleAndAmbiguitiesStayUnresolved() {
        CompilationUnit left = parse("package shared; public interface Port {}")
                .setStorage(Path.of("workspace/left/shared/Port.java"));
        CompilationUnit right = parse("package shared; public interface Port {}")
                .setStorage(Path.of("workspace/right/shared/Port.java"));
        CompilationUnit nearby = parse("package app; import shared.Port; public class Use {}")
                .setStorage(Path.of("workspace/right/app/Use.java"));
        CompilationUnit outside = parse("package app; import shared.Port; public class Use {}")
                .setStorage(Path.of("workspace/other/app/Use.java"));
        for (List<CompilationUnit> order : List.of(List.of(left, right), List.of(right, left))) {
            ProjectDeclarations declarations = ProjectDeclarations.of(order);
            assertThat(declarations.find("Port", nearby)).containsSame(right.getType(0));
            assertThat(declarations.find("shared.Port", nearby)).containsSame(right.getType(0));
            assertThat(declarations.find("Port", outside)).isEmpty();
        }
        CompilationUnit imported = parse("package app; import first.*; import second.*; public class Use {}");
        ProjectDeclarations declarations = ProjectDeclarations.of(List.of(parse("package first; public class Port {}"),
                parse("package second; public class Port {}")));
        assertThat(declarations.find("Port", imported)).isEmpty();
    }

    public static CompilationUnit parse(String code) {
        return new JavaParser().parse(code).getResult().orElseThrow();
    }
}
