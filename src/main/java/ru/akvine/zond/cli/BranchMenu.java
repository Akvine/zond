package ru.akvine.zond.cli;

import ru.akvine.zond.loaders.GitBranches;
import ru.akvine.zond.loaders.GitChangedFiles;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** Выбор пары веток без переключения рабочей копии. Отмена любого шага сохраняет прежние настройки. */
public record BranchMenu(ConsoleMenu menu, ConsoleInput input) {
    private static final String BACK = "Назад";

    public record Selection(String branch, String base) {
    }

    public Optional<Selection> choose(Path target) {
        Optional<GitBranches.Catalog> catalog;
        try {
            catalog = GitBranches.list(target);
        } catch (IllegalStateException exception) {
            System.out.println(exception.getMessage());
            return Optional.empty();
        }
        if (catalog.isEmpty()) {
            System.out.println("Git недоступен или выбранная папка вне репозитория. Можно проверить все файлы "
                    + "или изменения с прошлой проверки.");
            return Optional.empty();
        }
        if (catalog.get().names().isEmpty()) {
            System.out.println("В репозитории пока нет веток с коммитами.");
            return Optional.empty();
        }
        return choose(catalog.get());
    }

    public Optional<Selection> choose(GitBranches.Catalog catalog) {
        List<String> options = catalog.names().stream()
                .map(name -> name.equals(catalog.current()) ? name + " (текущая)" : name)
                .toList();
        int index = menu.choosePaged("Выберите ветку Git для проверки", List.of(), options, List.of(BACK)) - 1;
        if (index == catalog.names().size()) {
            return Optional.empty();
        }
        String branch = catalog.names().get(index);
        return chooseBase(catalog, branch).map(base -> new Selection(branch, base));
    }

    public Optional<String> chooseBase(GitBranches.Catalog catalog, String branch) {
        String suggested = GitBranches.suggestBase(catalog, branch);
        List<String> bases = catalog.names().stream().filter(name -> !name.equals(branch)).toList();
        List<String> automatic = suggested.isEmpty() ? List.of() : List.of("Автоматически (сейчас " + suggested + ")");
        int index = menu.choosePaged("С какой базой сравнить ветку " + branch + "?", automatic, bases,
                List.of("Ввести ветку, тег или коммит вручную", BACK)) - 1;
        if (!suggested.isEmpty()) {
            if (index == 0) {
                return Optional.of("");
            }
            index--;
        }
        if (index < bases.size()) {
            return Optional.of(bases.get(index));
        }
        return index == bases.size() ? readBase(branch) : Optional.empty();
    }

    public Optional<String> readBase(String branch) {
        while (true) {
            String answer = input.ask("База сравнения, например origin/main или v1.2.0 (Enter — отмена) ");
            if (answer.isEmpty()) {
                return Optional.empty();
            }
            if (answer.equals(branch)) {
                System.out.println("Укажите другую ветку, тег или коммит.");
                continue;
            }
            try {
                return Optional.of(GitChangedFiles.validate(answer));
            } catch (IllegalArgumentException exception) {
                System.out.println(exception.getMessage());
            }
        }
    }
}
