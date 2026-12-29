package ru.akvine.zond.loaders;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Name;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ImportNamePrecisionTest {
    @Test
    public void repeatedLookupsReuseQualifiedNamesWithUnchangedTraversalAndRanges() {
        CompilationUnit unit = parsed("""
                package team.orders;
                // Clients
                import team.api.Client;
                import java.util.*;
                import static java.util.Objects.requireNonNull;
                class Order { Client client; }
                """);
        String text = unit.toString();
        List<String> before = describeNames(unit);
        TypeImports imports = TypeImports.read(unit);
        ImportName.prepare(unit);
        ImportName.prepare(unit);

        for (ImportDeclaration declaration : unit.getImports()) {
            String qualified = declaration.getNameAsString();
            assertThat(declaration.getNameAsString()).isSameAs(qualified);
            assertThat(declaration.getName().getParentNode()).containsSame(declaration);
            assertThat(declaration.getName().getQualifier().orElseThrow().getParentNode())
                    .containsSame(declaration.getName());
        }
        assertThat(unit.toString()).isEqualTo(text);
        assertThat(describeNames(unit)).isEqualTo(before);
        assertThat(TypeImports.read(unit)).isEqualTo(imports);
        SourceFile source = new SourceFile(Path.of("Order.java"), unit);
        assertThat(source.nodesOf(Name.class)).containsExactlyElementsOf(unit.findAll(Name.class));
        assertThat(unit.findAll(Node.class)).allMatch(node -> node.getTokenRange().isEmpty());
    }

    @Test
    public void copiesAndEditsDoNotReuseStaleNames() {
        CompilationUnit unit = parsed("import sales.api.Order; class Demo {}");
        ImportName.prepare(unit);
        CompilationUnit copy = unit.clone();
        assertThat(copy).isEqualTo(unit);
        Name name = copy.getImport(0).getName();
        name.getQualifier().orElseThrow().getQualifier().orElseThrow().setIdentifier("stock");
        assertThat(name.asString()).isEqualTo("stock.api.Order");
        assertThat(unit.getImport(0).getNameAsString()).isEqualTo("sales.api.Order");

        Name original = unit.getImport(0).getName();
        original.setIdentifier("Line");
        assertThat(original.asString()).isEqualTo("sales.api.Line");
        original.setQualifier(new Name("warehouse"));
        assertThat(original.asString()).isEqualTo("warehouse.Line");
    }

    @Test
    public void keepsOrphanCommentsInTraversalOrder() {
        CompilationUnit unit = parsed("import java.util.List; class Demo {}");
        unit.getImport(0).addOrphanComment(new com.github.javaparser.ast.comments.BlockComment("keep order"));
        List<Node> order = unit.findAll(Node.class);
        ImportName.prepare(unit);
        assertThat(unit.findAll(Node.class)).containsExactlyElementsOf(order);
    }

    @Test
    public void preservesImportsWithMetadataOrTokens() {
        CompilationUnit unit = StaticJavaParser.parse("import net.shop.Cart; class Demo {}");
        Name name = unit.getImport(0).getName();
        ImportName.prepare(unit);
        assertThat(unit.getImport(0).getName()).isSameAs(name);
        FileSystemSourceLoader.dropTokens(unit);
        name.setBlockComment("keep this");
        ImportName.prepare(unit);
        assertThat(unit.getImport(0).getName()).isSameAs(name);
        assertThat(unit.toString()).contains("keep this");
    }

    private static List<String> describeNames(CompilationUnit unit) {
        return unit.findAll(Name.class).stream().map(name -> name.asString() + name.getRange()).toList();
    }

    private static CompilationUnit parsed(String code) {
        CompilationUnit unit = StaticJavaParser.parse(code);
        FileSystemSourceLoader.dropTokens(unit);
        return unit;
    }

    @Test
    public void cachedPackagesKeepAnnotationsPositionsAndIndependentCopy() {
        CompilationUnit unit = parsed("@Deprecated package com.company.orders.api;");
        String initialText = unit.toString();
        List<String> names = describeNames(unit);
        ImportName.prepare(unit);
        ImportName.prepare(unit);

        Name original = unit.getPackageDeclaration().orElseThrow().getName();
        assertThat(original.asString()).isEqualTo("com.company.orders.api").isSameAs(original.asString());
        assertThat(original.getParentNode()).containsSame(unit.getPackageDeclaration().orElseThrow());
        assertThat(describeNames(unit)).isEqualTo(names);
        assertThat(unit.toString()).isEqualTo(initialText);
        CompilationUnit copy = unit.clone();
        assertThat(copy).isEqualTo(unit);
        Name other = copy.getPackageDeclaration().orElseThrow().getName();
        other.getQualifier().orElseThrow().getQualifier().orElseThrow().setIdentifier("branch");
        assertThat(TypeImports.read(copy).packageName()).isEqualTo("com.branch.orders.api");
        assertThat(TypeImports.read(unit).packageName()).isEqualTo("com.company.orders.api");

        original.setQualifier(new Name("local"));
        assertThat(TypeImports.read(unit).packageName()).isEqualTo("local.api");
    }

    @Test
    public void preservesPackageTokensMetadataAndUnqualifiedNames() {
        CompilationUnit unit = StaticJavaParser.parse("package com.company.api; class Sample {}");
        Name name = unit.getPackageDeclaration().orElseThrow().getName();
        ImportName.prepare(unit);
        assertThat(unit.getPackageDeclaration().orElseThrow().getName()).isSameAs(name);
        FileSystemSourceLoader.dropTokens(unit);
        name.setBlockComment("visible");
        ImportName.prepare(unit);
        assertThat(unit.getPackageDeclaration().orElseThrow().getName()).isSameAs(name);
        assertThat(unit.toString()).contains("visible");

        CompilationUnit simple = parsed("package orders; class Sample {}");
        Name unchanged = simple.getPackageDeclaration().orElseThrow().getName();
        ImportName.prepare(simple);
        assertThat(simple.getPackageDeclaration().orElseThrow().getName()).isSameAs(unchanged);
    }
}
