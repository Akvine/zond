package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;

import static org.assertj.core.api.Assertions.assertThat;

public class AnonymousFieldAccuracyTest {
    @Test
    public void getterReadsAnonymousFieldWrittenThroughThis() {
        assertThat(RuleTests.lines(new UnusedCodeRule(), """
                interface Registry {
                    Registry CURRENT = new Registry() {
                        private String current;
                        public void save(String value) { this.current = value; }
                        public String get() { return current; }
                    };
                    public void save(String value);
                    public String get();
                }
                """)).isEmpty();
    }

    @Test
    public void separatesSiblingsAndSameNamedOuterFields() {
        assertThat(RuleTests.lines(new UnusedCodeRule(), """
                class Factory {
                    private int id;
                    public Object one = new Object() {
                        private int id;
                        public int value() { return this.id; }
                    };
                    public Object two = new Object() {
                        private int id;
                        public void save(int id) { this.id = id; }
                    };
                }
                """)).containsExactlyInAnyOrder(2, 8);
    }

    @Test
    public void respectsQualifiedOuterThisAndConstructorArguments() {
        assertThat(RuleTests.lines(new UnusedCodeRule(), """
                class Factory {
                    private String name;
                    private String prefix;
                    public Object build() {
                        return new Handler(prefix) {
                            private String name;
                            private String prefix;
                            public String value() { return Factory.this.name; }
                        };
                    }
                }
                """)).containsExactlyInAnyOrder(6, 7);
    }

    @Test
    public void shadowingAndUnusedPrivateGettersDoNotCreateExternalReads() {
        assertThat(RuleTests.lines(new UnusedCodeRule(), """
                class Factory {
                    public Object build() {
                        return new Object() {
                            private int count;
                            public int value(int count) { return count; }
                            private int hidden() { return count; }
                        };
                    }
                }
                """)).contains(4, 6);
    }
}
