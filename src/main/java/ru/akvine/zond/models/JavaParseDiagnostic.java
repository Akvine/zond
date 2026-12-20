package ru.akvine.zond.models;

import java.nio.file.Path;

/** Координаты относятся к исходному файлу, в том числе при восстановлении синтаксиса в памяти. */
public record JavaParseDiagnostic(Path file, int line, int column, String message, boolean recovered) {
    public String description() {
        String position = line > 0 ? ":" + line + (column > 0 ? ":" + column : "") : "";
        return file + position + " — " + message;
    }
}
