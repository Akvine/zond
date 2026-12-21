package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.CheckThenActRule;
import ru.akvine.zond.rules.logical.DefaultCharsetRule;
import ru.akvine.zond.rules.logical.IgnoredBooleanResultRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class AttemptAndCharsetPrecisionTest {
    @Test
    public void mockVerificationIsNotAnAttemptButRealWorkStillIs() {
        String code = """
                import static org.mockito.Mockito.verify;
                class JobsTest {
                    @Test public void capturesTimeout() {
                        provider.tryLock("job", () -> {});
                        verify(lock).tryLock(0, MILLISECONDS);
                        provider.tryLock("job", () -> { save(); });
                        verify(lock).tryLock(0, MILLISECONDS);
                        lock.tryLock();
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredBooleanResultRule(), code)).containsExactly(6, 8);
    }

    @Test
    public void sameNameInUserCodeDoesNotExemptTheOperation() {
        String code = """
                class Jobs {
                    public Lock verify(Lock lock) { return lock; }
                    public void run(Lock lock) { verify(lock).tryLock(); }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredBooleanResultRule(), code)).containsExactly(3);
    }

    @Test
    public void returnContractDependsOnPossibleImplementations() {
        String code = """
                interface Locks { boolean tryLock(); }
                final class Blocking implements Locks {
                    public boolean tryLock() { lock.lock(); return true; }
                }
                final class NonBlocking implements Locks {
                    public boolean tryLock() { return lock.tryLock(); }
                }
                class Jobs {
                    public void run(Blocking safe, NonBlocking risky, Locks injected) {
                        safe.tryLock();
                        risky.tryLock();
                        injected.tryLock();
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new IgnoredBooleanResultRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(11, 12);
        assertThat(findings.getLast().confidence()).isEqualTo(Confidence.SUSPICION);
    }

    @Test
    public void existingFileCanBeOverwrittenEvenAfterCreateNewFile() {
        String code = """
                class Writer {
                    public void run(File file) throws IOException {
                        file.createNewFile();
                        new FileWriter(file).close();
                    }
                }
                """;
        assertThat(RuleTests.check(new IgnoredBooleanResultRule(), code)).singleElement()
                .extracting(Violation::message).asString().contains("уже существует", "перезаписи");
    }

    @Test
    public void asciiLiteralMustReachTheConversionOnEveryPath() {
        String code = """
                class Messages {
                    public void write(boolean localized, String detail) {
                        String marker = "Unavailable";
                        emit(marker.getBytes());
                        if (localized) { marker = detail; }
                        emit(marker.getBytes());
                        String warning = "Ошибка";
                        emit(warning.getBytes());
                    }
                }
                """;
        assertThat(RuleTests.lines(new DefaultCharsetRule(), code)).containsExactly(6, 8);
    }

    @Test
    public void distinguishIndependentKeysEquivalentWritesAndRealRaces() {
        String code = """
                class Cache {
                    private final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();
                    public void update(String key, String value) {
                        if (cache.containsKey("a")) { cache.put("b", value); }
                        if (cache.containsKey(key)) { this.cache.remove(key); }
                        if (cache.containsKey(key)) { cache.replace(key, value); } else { cache.put(key, value); }
                        if (!cache.containsKey(key)) { cache.put(key, value); }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new CheckThenActRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(5, 6, 7);
        assertThat(findings.get(1).confidence()).isEqualTo(Confidence.SUSPICION);
    }
}
