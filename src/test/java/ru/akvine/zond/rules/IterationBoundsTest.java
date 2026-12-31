package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.RegexInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

public class IterationBoundsTest {
    @Test
    public void repositoryFixtureSeparatesOneQueryFromOneQueryPerId() {
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), """
                class OrderQueries {
                    public static int first(OrderRepository repository, int[] ids) {
                        for (int id : ids) {
                            return repository.findById(id);
                        }
                        return -1;
                    }
                    public static int all(OrderRepository repository, int[] ids) {
                        int result = 0;
                        for (int id : ids) {
                            result += repository.findById(id);
                        }
                        return result;
                    }
                    public static int singleton(OrderRepository repository, int id) {
                        int result = 0;
                        for (int current : new int[]{id}) {
                            result += repository.findById(current);
                        }
                        return result;
                    }
                    public static int limited(OrderRepository repository, int[] ids) {
                        return java.util.Arrays.stream(ids).limit(1).map(repository::findById).sum();
                    }
                }
                """)).containsExactly(11);
    }

    @Test
    public void enhancedForUsesStableLengthAndKeepsTheOuterIteration() {
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), """
                class Orders {
                    void load(OrderRepository repository, int[] ids, int id) {
                        for (int item : new int[]{id}) repository.findById(item);
                        for (int item : new int[1]) repository.findById(item);
                        int[] one = {id};
                        for (int item : one) repository.findById(item);
                        int[] changed = {id};
                        changed = ids;
                        for (int item : changed) repository.findById(item);
                        for (int item : new int[]{id, id}) repository.findById(item);
                        for (int item : ids) {
                            for (int child : new int[]{item}) repository.findById(child);
                        }
                        for (int item : ids) {
                            for (int child : ids) { repository.findById(child); break; }
                        }
                    }
                }
                """)).containsExactlyInAnyOrder(9, 10, 12, 15);
    }

    @Test
    public void countedLoopMustReachTheSecondIterationWithoutMutatingTheCounter() {
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), """
                class Orders {
                    void load(OrderRepository repository, int[] ids) {
                        for (int i = 0; i < 1; i++) repository.findById(i);
                        for (int i = 0; i <= 1; i++) repository.findById(i);
                        for (int i = 1; i > 0; --i) repository.findById(i);
                        int[] one = {42};
                        for (int i = 0; i < one.length; i++) repository.findById(one[i]);
                        for (int i = 0; i < ids.length; i++) repository.findById(ids[i]);
                        for (int i = 0; i < 1; i++) {
                            repository.findById(i);
                            if (retry()) i--;
                        }
                        for (int i = 2147483647; i <= 2147483647; i++) repository.findById(i);
                    }
                }
                """)).containsExactlyInAnyOrder(4, 8, 10, 13);
    }

    @Test
    public void boundAppliesOnlyToDownstreamCallsUntilAnExpandingStage() {
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), """
                class Orders {
                    void load(OrderRepository repository, int[] ids, int n) {
                        Arrays.stream(ids).limit(1).map(repository::findById).sum();
                        Arrays.stream(ids).limit(1).filter(x -> x > 0).map(x -> repository.findById(x)).sum();
                        Arrays.stream(ids).map(repository::findById).limit(1).sum();
                        Arrays.stream(ids).limit(2).map(repository::findById).sum();
                        Arrays.stream(ids).limit(1).flatMap(x -> Arrays.stream(ids)).map(repository::findById).sum();
                        Arrays.stream(ids).flatMap(x -> Arrays.stream(ids)).limit(1).map(repository::findById).sum();
                        Arrays.stream(ids).limit(2).skip(1).map(repository::findById).sum();
                        Arrays.stream(ids).limit(n).map(x -> { return repository.findById(x); }).sum();
                        for (int outer : ids) {
                            Arrays.stream(ids).limit(1).map(repository::findById).sum();
                            Arrays.stream(ids).limit(1).map(x -> repository.findById(x)).sum();
                        }
                        Arrays.stream(ids).map(repository::findById).filter(x -> x > 0).limit(1).sum();
                        Arrays.stream(ids).parallel().map(repository::findById).limit(1).sum();
                    }
                }
                """)).containsExactlyInAnyOrder(6, 7, 10, 12, 13, 15, 16);
    }

    @Test
    public void fixedFactoriesAndVarargsAreDistinguishedInOtherRules() {
        assertThat(RuleTests.lines(new RegexInLoopRule(), """
                class Example {
                    void read(String[] words) {
                        for (String word : List.of("one")) Pattern.compile("[a-z]+");
                        for (String word : List.of(words)) Pattern.compile("[a-z]+");
                        Stream.of("one").forEach(s -> Pattern.compile("[a-z]+"));
                        Stream.of(words).forEach(s -> Pattern.compile("[a-z]+"));
                        IntStream.range(5, 6).forEach(i -> Pattern.compile("[a-z]+"));
                        IntStream.rangeClosed(5, 6).forEach(i -> Pattern.compile("[a-z]+"));
                        Arrays.stream(words).limit(1).mapMulti((s, out) -> {
                            out.accept(s); out.accept(s);
                        }).forEach(s -> Pattern.compile("[a-z]+"));
                    }
                }
                """)).containsExactlyInAnyOrder(4, 6, 8, 11);
    }
}
