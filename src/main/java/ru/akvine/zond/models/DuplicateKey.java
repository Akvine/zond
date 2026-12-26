package ru.akvine.zond.models;

/** Повтор внутри одного словаря. Значения настроек в диагностику не попадают. */
public record DuplicateKey(String key, int firstLine, int line) {
}
