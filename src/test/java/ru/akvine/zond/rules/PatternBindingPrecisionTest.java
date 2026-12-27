package ru.akvine.zond.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.ReferenceEqualityRule;
import ru.akvine.zond.rules.support.LocalTypes;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class PatternBindingPrecisionTest {
    @Test
    public void successfulMatchDoesNotReuseLocalsOfEarlierBranch() {
        String code = """
                class Account {
                    public boolean owns(Object person, Account parent, boolean external) {
                        if (external) {
                            String owner = "customer";
                            return owner == person;
                        }
                        return person instanceof Account owner && parent == owner;
                    }
                }
                """;
        List<NameExpr> uses = references(code, "owner");
        assertThat(LocalTypes.typeOf(uses.getFirst())).contains("String");
        assertThat(LocalTypes.typeOf(uses.getLast())).contains("Account");
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), code)).containsExactly(5);
    }

    @Test
    public void successfulMatchExtendsPastNegativeGuardAndAcrossDisjunction() {
        String code = """
                class Handler {
                    private Long text;
                    public int size(Object value) {
                        if (!(value instanceof String text) || text.isBlank()) {
                            return text.intValue();
                        }
                        return text.length();
                    }
                }
                """;
        List<NameExpr> uses = references(code, "text");
        assertThat(uses).hasSize(3);
        assertThat(LocalTypes.typeOf(uses.getFirst())).contains("String");
        assertThat(LocalTypes.typeOf(uses.get(1))).contains("Long");
        assertThat(LocalTypes.findDeclaration(uses.getLast()).orElseThrow())
                .isSameAs(LocalTypes.findDeclaration(uses.getFirst()).orElseThrow())
                .isInstanceOf(TypePatternExpr.class);
    }

    @Test
    public void eachSwitchArmAndRecordPatternIntroduceSeparateBindings() {
        String code = """
                record Label(String text) {
                    public int size(Object value) {
                        return switch (value) {
                            case Label(String item) when item != null -> item.length();
                            case Long item -> item.intValue();
                            default -> 0;
                        };
                    }
                }
                """;
        List<NameExpr> uses = references(code, "item");
        assertThat(uses).hasSize(3);
        assertThat(LocalTypes.typeOf(uses.get(0))).contains("String");
        assertThat(LocalTypes.typeOf(uses.get(1))).contains("String");
        assertThat(LocalTypes.typeOf(uses.get(2))).contains("Long");
    }

    @Test
    public void recordComponentsShareIdentityWithExplicitFieldAccess() {
        String code = """
                record Row(String item) {
                    public boolean matches(Integer id) {
                        return item.equals(this.item) && id != null;
                    }
                }
                """;
        NameExpr usage = references(code, "item").getFirst();
        assertThat(LocalTypes.typeOf(usage)).contains("String");
        assertThat(LocalTypes.isLocal(usage, "item")).isFalse();
        assertThat(LocalTypes.isLocal(usage, "id")).isTrue();
        assertThat(LocalTypes.findDeclaration(usage).orElseThrow()).isSameAs(
                LocalTypes.findDeclaration(usage.findCompilationUnit().orElseThrow()
                        .findFirst(FieldAccessExpr.class).orElseThrow()).orElseThrow());
    }

    private List<NameExpr> references(String code, String name) {
        CompilationUnit unit = RuleTests.parse(Path.of("Sample.java"), code).unit();
        return unit.findAll(NameExpr.class, reference -> reference.getNameAsString().equals(name));
    }

    @Test
    public void savedTestDoesNotIntroducePatternBindingOutsideInitializer() {
        List<NameExpr> uses = references("""
                class Handler {
                    private Long text;
                    public int size(Object value) {
                        boolean string = value instanceof String text;
                        if (string) { return text.intValue(); }
                        return 0;
                    }
                }
                """, "text");
        assertThat(LocalTypes.typeOf(uses.getFirst())).contains("Long");
    }

    @Test
    public void loopExitAndNestedLambdaRetainTheMatch() {
        List<NameExpr> uses = references("""
                import java.util.function.IntSupplier;
                class Handler {
                    public IntSupplier size(Object obj) {
                        while (!(obj instanceof String text)) { obj = obj.toString(); }
                        return () -> text.length();
                    }
                }
                """, "text");
        assertThat(LocalTypes.typeOf(uses.getFirst())).contains("String");
    }

    @Test
    public void aFlagAndReassignmentInOneMethodDoNotReenterTypeResolution() {
        List<NameExpr> uses = references("""
                class Handler {
                    public int size(boolean flag, Object value) {
                        if (flag && value instanceof String text) {
                            text = text.trim();
                            return text.length();
                        }
                        return 0;
                    }
                }
                """, "text");
        assertThat(uses).hasSize(3).allMatch(reference -> LocalTypes.typeOf(reference).orElseThrow().equals("String"));
    }
}
