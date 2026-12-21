package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.exceptions.FutureWithoutErrorHandlingRule;
import ru.akvine.zond.rules.performance.WholeUploadInMemoryRule;
import ru.akvine.zond.rules.security.SecretComparisonRule;

import static org.assertj.core.api.Assertions.assertThat;

public class AsyncAndRequestContextPrecisionTest {
    @Test
    public void collectedFutureIsReturnedByTheLambdaButAConsumerLosesIt() {
        assertThat(RuleTests.lines(new FutureWithoutErrorHandlingRule(), """
                class Sender {
                    void run(List<Job> jobs) {
                        List<CompletableFuture<String>> results = jobs.stream()
                                .map(job -> CompletableFuture.supplyAsync(job::send)).toList();
                        CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).join();
                        jobs.forEach(job -> CompletableFuture.runAsync(job::send));
                        jobs.stream().map(job -> {
                            CompletableFuture.runAsync(job::send);
                            return job;
                        }).toList();
                        Supplier<CompletableFuture<Void>> pending = () -> CompletableFuture.runAsync(this::retry);
                        Runnable discarded = () -> CompletableFuture.runAsync(this::retry);
                    }
                }
                """)).containsExactly(6, 8, 12);
    }

    @Test
    public void asyncHandlersParenthesesAndUserDefinedFactories() {
        assertThat(RuleTests.lines(new FutureWithoutErrorHandlingRule(), """
                import static java.util.concurrent.CompletableFuture.runAsync;
                class Jobs {
                    void execute() {
                        runAsync(this::work).whenCompleteAsync(this::log);
                        CompletableFuture.runAsync(this::work).exceptionallyComposeAsync(this::report);
                        (CompletableFuture.runAsync(this::work)).thenRun(this::finish);
                        executor.runAsync(this::work);
                        runAsync(this::work);
                    }
                }
                """)).containsExactly(6, 8);
    }

    @Test
    public void internalResourceAndUploadAreDifferentSources() {
        assertThat(RuleTests.lines(new WholeUploadInMemoryRule(), """
                class Assets {
                    void load(HttpServletRequest request, MultipartFile upload) throws Exception {
                        ClassPathResource fallback = new ClassPathResource("default.png");
                        use(fallback.getInputStream().readAllBytes());
                        use(upload.getInputStream().readAllBytes());
                        if (request.getContentLengthLong() > 4096) { return; }
                        use(request.getInputStream().readAllBytes());
                        use(upload.getBytes());
                    }
                }
                """)).containsExactly(5, 7, 8);
    }

    @Test
    public void passwordFormValidationDoesNotSkipAComparisonWithStoredData() {
        assertThat(RuleTests.lines(new SecretComparisonRule(), """
                class Account {
                    void change(ChangeRequest data, ChangeRequest other, User user) {
                        verify(data.getNewPassword().equals(data.getCurrentPassword()));
                        verify(data.getPasswordConfirmation().equals(data.getNewPassword()));
                        verify(data.getNewPassword().equals(other.getCurrentPassword()));
                        verify(user.getPassword().equals(data.getCurrentPassword()));
                        verify(user.getNewPassword().equals(user.getCurrentPassword()));
                    }
                }
                """)).containsExactly(5, 6, 7);
    }
}
