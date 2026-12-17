package ru.akvine.zond.cli;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.loaders.ProjectDirectories;
import ru.akvine.zond.models.MenuPage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Выбор папки в консоли: показывает вложенные папки, позволяет ходить по ним и вводить путь вручную
 */
@Component
@RequiredArgsConstructor
public class FolderPicker {
    private static final String JAVA_EXTENSION = ".java";
    private static final String PARENT = ".. (на уровень выше)";

    private final ConsoleInput input;
    private int pageSize = MenuPage.DEFAULT_SIZE;

    @Value(MenuPage.SETTING)
    public void setPageSize(String configured) {
        pageSize = MenuPage.size(configured);
    }

    /**
     * @param start    с какой папки начать
     * @param allowNew можно ли выбрать папку, которой еще нет (она будет создана позже)
     * @return выбранная папка либо пусто, если пользователь отказался от выбора
     * @throws InputClosedException если ввод закончился
     */
    public Optional<Path> pick(Path start, String title, boolean allowNew) {
        Path current = start.toAbsolutePath().normalize();
        while (!Files.isDirectory(current) && current.getParent() != null) {
            current = current.getParent();
        }

        List<Path> entries = listEntries(current);
        Deque<Integer> parentPages = new ArrayDeque<>();
        int pageNumber = 1;
        while (true) {
            MenuPage<Path> page = MenuPage.of(entries, pageNumber, pageSize);
            print(title, current, page);
            String answer = input.ask("Номер, путь к папке или пустая строка для отмены: ");
            OptionalInt next = ConsoleMenu.pageCommand(answer, page);
            if (next.isPresent()) {
                pageNumber = next.getAsInt();
                continue;
            }
            String value = unquote(answer);
            if (value.isEmpty()) {
                return Optional.empty();
            }

            Optional<Integer> number = parseNumber(answer);
            if (number.isPresent()) {
                int choice = number.get();
                if (choice == 0) {
                    return Optional.of(current);
                }
                if (choice == 1 && current.getParent() != null) {
                    current = current.getParent();
                    pageNumber = parentPages.isEmpty() ? 1 : parentPages.pop();
                } else {
                    int index = choice - firstFolderNumber(current);
                    if (index < 0 || index >= page.items().size()) {
                        System.out.println("Нет пункта с номером " + choice);
                        continue;
                    }
                    parentPages.push(page.number());
                    current = page.items().get(index);
                    pageNumber = 1;
                }
                entries = listEntries(current);
                continue;
            }

            // Введенный путь выбирается сразу: относительный отсчитывается от показанной папки
            try {
                Path typed = current.resolve(value).normalize();
                if (Files.isDirectory(typed) || isJavaFile(typed) || allowNew) {
                    return Optional.of(typed);
                }
                System.out.println("Папка не найдена: " + typed);
            } catch (InvalidPathException exception) {
                System.out.println("Недопустимый путь " + value);
            }
        }
    }

    public int firstFolderNumber(Path current) {
        return current.getParent() == null ? 1 : 2;
    }

    public void print(String title, Path current, MenuPage<Path> page) {
        System.out.println();
        System.out.println(title);
        System.out.println("Папка: " + current);
        System.out.println("  0. Выбрать эту папку");
        if (current.getParent() != null) {
            System.out.println("  1. " + PARENT);
        }
        int number = firstFolderNumber(current);
        for (Path entry : page.items()) {
            System.out.println("  " + number + ". " + entry.getFileName());
            number++;
        }
        ConsoleMenu.printNavigation(page);
    }

    // Один список на открытую папку. Перелистывание не обращается к файловой системе.
    private List<Path> listEntries(Path directory) {
        try {
            return ProjectDirectories.list(directory);
        } catch (IOException | RuntimeException exception) {
            System.out.println("Не удалось прочитать содержимое папки: " + exception.getMessage());
            return List.of();
        }
    }

    private Optional<Integer> parseNumber(String text) {
        try {
            return Optional.of(Integer.parseInt(text));
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
    }

    // Сканировать можно и отдельный файл
    private boolean isJavaFile(Path path) {
        return Files.isRegularFile(path) && path.getFileName().toString().endsWith(JAVA_EXTENSION);
    }

    // Проводник Windows при "Копировать как путь" оборачивает путь в кавычки
    private String unquote(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }
}
