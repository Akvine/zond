package ru.akvine.zond.models;

import java.util.List;

/** Страница списка папок или веток. Нумерация с единицы, смещение внутри исходного списка с нуля. */
public record MenuPage<T>(List<T> items, int number, int pages, int total, int offset) {
    public static final int DEFAULT_SIZE = 10;
    public static final int MAX_SIZE = 100;
    public static final String SETTING = "${zond.ui.page-size:" + DEFAULT_SIZE + "}";

    public MenuPage {
        items = List.copyOf(items);
    }

    public static int size(int configured) {
        return configured >= 1 && configured <= MAX_SIZE ? configured : DEFAULT_SIZE;
    }

    public static int size(String configured) {
        if (configured == null || configured.isBlank()) {
            return DEFAULT_SIZE;
        }
        try {
            return size(Integer.parseInt(configured.trim()));
        } catch (NumberFormatException invalid) {
            return DEFAULT_SIZE;
        }
    }

    public static int containing(int index, int pageSize) {
        return index < 0 ? 1 : 1 + index / size(pageSize);
    }

    /** Если между запросами часть папок или веток исчезла, показываем последнюю доступную страницу. */
    public static <T> MenuPage<T> of(List<T> source, int number, int pageSize) {
        int total = source.size();
        int pages = containing(total - 1, pageSize);
        int page = Math.clamp(number, 1, pages);
        int size = size(pageSize);
        int offset = (page - 1) * size;
        int end = offset + Math.min(size, total - offset);
        return new MenuPage<>(source.subList(offset, end), page, pages, total, offset);
    }
}
