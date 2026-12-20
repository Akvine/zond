package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class JmixBomTest {
    @Test
    public void conditionalAssignmentCannotLeaveAnEarlierVersionExact() {
        assertThat(JmixBom.version("""
                jmix { bomVersion = '1.3.0' }
                if (true) { jmix.bomVersion = '1.4.0' }
                """, false)).contains("");
        assertThat(JmixBom.version("""
                jmix { bomVersion = '1.3.0'; if (enabled) { bomVersion = nextVersion } }
                """, false)).contains("");
    }

    @Test
    public void conditionalChildAssignmentBlocksInheritedVersion() {
        String root = "subprojects { jmix { bomVersion = '1.3.0' } }";
        String child = "if (enabled) { jmix { bomVersion = '1.4.0' } }";
        assertThat(JmixBom.version(root, true)).contains("1.3.0");
        assertThat(JmixBom.version(child, false).or(() -> JmixBom.version(root, true))).contains("");
        assertThat(JmixBom.version("subprojects { " + child + " }", true)).contains("");
    }

    @Test
    public void unrelatedSettingsComparisonsAndChildOverridesDoNotChangeProjectVersion() {
        String script = """
                jmix.bomVersion = '1.3.0'
                if (jmix.bomVersion == '1.3.0') { other { bomVersion = '2.0' } }
                subprojects { jmix.bomVersion = '1.4.0' }
                // if (enabled) { jmix.bomVersion = '2.0' }
                println "jmix { bomVersion = '2.0' }"
                """;
        assertThat(JmixBom.version(script, false)).contains("1.3.0");
        assertThat(JmixBom.version(script, true)).contains("1.4.0");
    }
}
