package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.DeleteOneByOneRule;
import ru.akvine.zond.rules.performance.UnboundedInClauseRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class RepositoryInvocationPrecisionTest {
    @Test
    public void customDeleteMethodsAreNotInheritedJpaOperations() {
        String example = """
                interface ItemRepository extends JpaRepository<Item, Long> {
                    @Modifying @Query("delete from Item r where r.id in :keys")
                    void deleteAll(@Param("keys") Collection<Long> ids);
                }
                interface IndexRepository { void deleteAll(); }
                class Cache implements IndexRepository { public void deleteAll() { redis.deleteByPrefix(prefix); } }
                class Service {
                    private ItemRepository itemRepository;
                    private IndexRepository indexRepository;
                    public void cleanup() {
                        List<Long> ids = itemRepository.findOld().stream().map(Item::getId).toList();
                        itemRepository.deleteAll(ids);
                        itemRepository.deleteAll();
                        indexRepository.deleteAll();
                    }
                }
                """;
        assertThat(RuleTests.lines(new DeleteOneByOneRule(), example)).containsExactly(13);
        assertThat(RuleTests.lines(new UnboundedInClauseRule(), example)).containsExactly(12);
    }

    @Test
    public void matchOnlyInArgumentsByNamePositionAndOverload() {
        String example = """
                interface ItemRepository extends JpaRepository<Item, Long> {
                    @Query("from Item i where i.owner = :owner and i.id in (:values)")
                    List<Item> active(@Param("owner") Long owner, @Param("values") List<Long> ids);
                    @Query("from Item i where i.owner = :owner and i.id = :id")
                    List<Item> active(Long owner, Long id);
                    @Query("from Item i where i.owner = ?1 and i.id IN ?2")
                    List<Item> other(Long owner, List<Long> ids);
                    @Query("from Item i where i.key = ':x in (:ids)' /* in :ids */")
                    List<Item> example(List<Long> ids);
                }
                class Service {
                    private ItemRepository itemRepository;
                    public void run() {
                        Long owner = itemRepository.findAny().getId();
                        List<Long> ids = itemRepository.findIds();
                        itemRepository.active(owner, List.of(1L));
                        itemRepository.active(owner, ids);
                        itemRepository.active(owner, owner);
                        itemRepository.other(owner, ids);
                        itemRepository.example(ids);
                    }
                }
                """;
        List<Violation> issues = RuleTests.check(new UnboundedInClauseRule(), example);
        assertThat(issues).extracting(Violation::line).containsExactly(17, 19);
        assertThat(issues).allMatch(issue -> issue.message().contains("'ids'") && !issue.message().contains("'owner'"));
    }

    @Test
    public void unrelatedSplitOrPartitionDoesNotBoundOtherLists() {
        String example = """
                class Service {
                    private ItemRepository itemRepository;
                    public void run(String text) {
                        List<Long> ids = itemRepository.findIds();
                        String[] parts = text.split(",");
                        itemRepository.findByIdIn(ids.subList(0, 100));
                        itemRepository.findByIdIn(ids.stream().limit(50).toList());
                        itemRepository.findByIdIn(ids);
                    }
                    @PostMapping public void input(@RequestBody @Size(min = 1) List<Long> ids) {
                        itemRepository.findAllById(ids);
                    }
                    @PostMapping public void bounded(@RequestBody @Size(max = 100) List<Long> ids) {
                        itemRepository.findAllById(ids);
                    }
                }
                """;
        assertThat(RuleTests.lines(new UnboundedInClauseRule(), example)).containsExactly(8, 11);
    }
}
