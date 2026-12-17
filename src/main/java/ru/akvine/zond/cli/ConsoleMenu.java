package ru.akvine.zond.cli;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.models.MenuPage;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.regex.Pattern;

/**
 * Нумерованное меню: печатает пункты и ждет, пока пользователь выберет один из них
 */
@Component
@RequiredArgsConstructor
public class ConsoleMenu {
    private static final String PROMPT = "Выберите пункт: ";
    private static final Pattern PAGE_NUMBER = Pattern.compile("#[0-9]+");
    private final ConsoleInput input;
    private int pageSize = MenuPage.DEFAULT_SIZE;

    @Value(MenuPage.SETTING)
    public void setPageSize(String configured) {
        pageSize = MenuPage.size(configured);
    }

    /**
     * @return номер выбранного пункта, начиная с 1
     * @throws InputClosedException если ввод закончился
     */
    public int choose(String title, List<String> items) {
        printOptions(title, items);
        while (true) {
            int choice = parseChoice(input.ask(PROMPT), items.size());
            if (choice > 0) {
                return choice;
            }
        }
    }

    /**
     * Закреплённые команды до и после списка доступны на каждой странице.
     * @return номер пункта во всём меню, включая команды, начиная с 1
     */
    public int choosePaged(String title, List<String> before, List<String> items, List<String> after) {
        int number = 1;
        while (true) {
            MenuPage<String> page = MenuPage.of(items, number, pageSize);
            List<String> visible = new ArrayList<>(before);
            visible.addAll(page.items());
            visible.addAll(after);
            printOptions(title, visible);
            printNavigation(page);

            String answer = input.ask(PROMPT);
            OptionalInt next = pageCommand(answer, page);
            if (next.isPresent()) {
                number = next.getAsInt();
                continue;
            }
            int choice = parseChoice(answer, visible.size());
            if (choice == 0) {
                continue;
            }
            if (choice <= before.size()) {
                return choice;
            }
            if (choice <= before.size() + page.items().size()) {
                return choice + page.offset();
            }
            return choice + page.total() - page.items().size();
        }
    }

    public static void printOptions(String title, List<String> items) {
        System.out.println();
        System.out.println(title);
        for (int index = 0; index < items.size(); index++) {
            System.out.println("  " + (index + 1) + ". " + items.get(index));
        }
    }

    public static void printNavigation(MenuPage<?> page) {
        if (page.pages() > 1) {
            System.out.println("Страница " + page.number() + " из " + page.pages() + " · всего " + page.total()
                    + " · n — вперёд, p — назад, #номер — перейти к странице");
        }
    }

    public static OptionalInt pageCommand(String answer, MenuPage<?> page) {
        if (page.pages() == 1) {
            return OptionalInt.empty();
        }
        if ("n".equalsIgnoreCase(answer)) {
            return OptionalInt.of(page.number() < page.pages() ? page.number() + 1 : page.number());
        }
        if ("p".equalsIgnoreCase(answer)) {
            return OptionalInt.of(Math.max(1, page.number() - 1));
        }
        if (PAGE_NUMBER.matcher(answer).matches()) {
            int number = parseChoice(answer.substring(1), page.pages());
            return OptionalInt.of(number == 0 ? page.number() : number);
        }
        return OptionalInt.empty();
    }

    public static int parseChoice(String answer, int size) {
        try {
            int choice = Integer.parseInt(answer);
            if (choice >= 1 && choice <= size) {
                return choice;
            }
        } catch (NumberFormatException exception) {
            // Не число или превышен диапазон int.
        }
        System.out.println("Введите число от 1 до " + size);
        return 0;
    }
}
