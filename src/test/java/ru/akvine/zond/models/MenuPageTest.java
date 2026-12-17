package ru.akvine.zond.models;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MenuPageTest {
    @Test
    public void emptyAndExactlyFullListsHaveNoExtraPage() {
        MenuPage<String> empty = MenuPage.of(List.of(), 3, 10);
        assertThat(empty.items()).isEmpty();
        assertThat(empty.number()).isOne();
        assertThat(empty.pages()).isOne();
        assertThat(empty.total()).isZero();

        MenuPage<String> full = MenuPage.of(List.of("a", "b", "c", "d"), 2, 2);
        assertThat(full.pages()).isEqualTo(2);
        assertThat(full.items()).containsExactly("c", "d");
        assertThat(full.offset()).isEqualTo(2);
    }

    @Test
    public void clampsOutOfRangePagesAndPreservesTheDisplayedItems() {
        List<String> names = new ArrayList<>(List.of("a", "b", "c", "d", "e"));
        assertThat(MenuPage.of(names, 0, 2).items()).containsExactly("a", "b");
        MenuPage<String> last = MenuPage.of(names, Integer.MAX_VALUE, 2);
        names.clear();
        assertThat(last.items()).containsExactly("e");
        assertThat(last.number()).isEqualTo(3);
        assertThat(last.total()).isEqualTo(5);
        assertThat(last.pages()).isEqualTo(3);
        assertThat(MenuPage.containing(4, 2)).isEqualTo(last.number());
        assertThat(MenuPage.containing(-1, 2)).isOne();
    }

    @Test
    public void supportsCustomSizeAndFallsBackForInvalidSettings() {
        assertThat(MenuPage.size(" 1 ")).isOne();
        assertThat(MenuPage.size("100")).isEqualTo(100);
        for (String invalid : List.of("0", "-1", "101", "", "many", "99999999999")) {
            assertThat(MenuPage.size(invalid)).isEqualTo(10);
        }
        assertThat(MenuPage.of(Collections.nCopies(11, "name"), 2, 0).items()).hasSize(1);
    }
}
