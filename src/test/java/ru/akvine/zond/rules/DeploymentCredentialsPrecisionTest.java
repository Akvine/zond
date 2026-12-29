package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.security.CiSecretInVariablesRule;
import ru.akvine.zond.rules.security.ComposeSecretInEnvironmentRule;
import ru.akvine.zond.rules.security.DockerSecretInImageRule;
import ru.akvine.zond.rules.security.HelmValuesSecretRule;
import ru.akvine.zond.rules.security.KubernetesSecretInManifestRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class DeploymentCredentialsPrecisionTest {
    @TempDir
    public Path folder;

    @Test
    public void composeMapAndListFormsShareTheSameFallbackRules() {
        ProjectFixture fixture = new ProjectFixture(folder).write("compose.yml", """
                services:
                  one:
                    image: demo
                    environment:
                      DB_PASSWORD: ${PASS:?required}
                      API_TOKEN: ${TOKEN:-${ALTERNATE}}
                      CLIENT_SECRET: ${SECRET:-OnlyFixture94!_}
                  two:
                    image: demo
                    environment:
                      - API_KEY=${KEY?required}
                      - DB_PASSWORD=${PASS-OnlyFixture45!_}
                """);
        assertThat(fixture.lines(new ComposeSecretInEnvironmentRule()))
                .containsExactlyInAnyOrder("compose.yml:7", "compose.yml:12");
    }

    @Test
    public void supportsKeyValueListsInHelmAndProtectsReferences() {
        ProjectFixture fixture = new ProjectFixture(folder)
                .write("deployment/Chart.yaml", "apiVersion: v2\nname: training\nversion: 0.1.0\n")
                .write("deployment/values.yaml", """
                        env:
                          - name: DB_PASSWORD
                            value: OnlyFixture94!_
                          - name: ACCESS_TOKEN
                            valueFrom:
                              secretKeyRef:
                                name: demo
                                key: token
                        auth:
                          existingSecret: database-credentials
                          signingKey: OnlyFixture94!_
                          token: 'ENC[AES256_GCM,data:synthetic]'
                        """);
        assertThat(fixture.lines(new HelmValuesSecretRule()))
                .containsExactlyInAnyOrder("values.yaml:3", "values.yaml:11");
    }

    @Test
    public void respectsLineNumbersWithinKubernetesConfigMapBlocks() {
        ProjectFixture fixture = new ProjectFixture(folder).write("deployment/settings.yml", """
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: settings
                data:
                  app.properties: |
                    db.user=reader
                    db.password=${EXTERNAL:OnlyFixture94!_}
                  app.yml: |
                    client:
                      secret: OnlyFixture65!_
                      apiKey: ${EXTERNAL}
                  banner.txt: |
                    password=instruction
                """);
        assertThat(fixture.lines(new KubernetesSecretInManifestRule()))
                .containsExactlyInAnyOrder("settings.yml:8", "settings.yml:11");
    }

    @Test
    public void avoidsPromotingPipelineAndDockerReferencesToSecrets() {
        ProjectFixture fixture = new ProjectFixture(folder)
                .write("Dockerfile", """
                        FROM scratch
                        ARG DB_PASSWORD=${PASS}
                        ENV API_KEY=${KEY:-OnlyFixture87!_}
                        ENV SESSION_TOKEN=${RUNTIME_TOKEN}
                        """)
                .write(".gitlab-ci.yml", """
                        variables:
                          API_KEY: $CI_TOKEN
                          DB_PASSWORD: ${DB_PASSWORD:?define}
                          SIGNING_KEY: OnlyFixture94!_
                        """);
        assertThat(fixture.lines(new DockerSecretInImageRule())).containsExactly("Dockerfile:3");
        assertThat(fixture.lines(new CiSecretInVariablesRule())).containsExactly(".gitlab-ci.yml:4");
    }
}
