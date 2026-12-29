package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.rules.support.privacy.PersonalData.Address;

import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Декодируем только разделители почты. Границы возвращаем в исходном тексте для маскирования. */
public final class ContactText {
    private static final int CHUNK = 65_536;
    private static final int MARGIN = 8_192;
    private static final Pattern ENCODED_AT = Pattern.compile(
            "(?i)%40|&#(?:0{0,3}64|x0{0,3}40);|&commat;|\\\\u0040|\\[at]|\\(at\\)");
    private static final Pattern SEPARATOR = Pattern.compile(
            "(?i)(%40|&#(?:0{0,3}64|x0{0,3}40);|&commat;|\\\\u0040|\\h{0,5}(?:\\[at]|\\(at\\))\\h{0,5})"
                    + "|(%2e|&#(?:0{0,3}46|x0{0,3}2e);|&period;|\\\\u002e|\\h{0,5}(?:\\[dot]|\\(dot\\))\\h{0,5})"
                    + "|%2b|&#43;|\\\\u002b");
    private static final Pattern REMOTE_COMMAND = Pattern.compile(
            "(?i)(?:^|[\\s;&|\"'])(?:ssh|scp|sftp|rsync|ssh-copy-id)(?:\\.exe)?\\h[^\\r\\n;&|]{0,384}$");
    private static final Pattern ORACLE = Pattern.compile("(?i)jdbc:oracle:(?:thin|oci):[^\\s@]{1,256}[/]$");

    private ContactText() {
    }

    public static boolean hasAddressSignal(String text) {
        return text.indexOf('@') >= 0 || hasEscape(text) && ENCODED_AT.matcher(text).find();
    }

    public static boolean hasEscape(String text) {
        return text.indexOf('%') >= 0 || text.indexOf('&') >= 0 || text.indexOf('\\') >= 0
                || text.indexOf('[') >= 0 || text.indexOf('(') >= 0;
    }

    public static void addresses(String text, Consumer<Address> sink) {
        if (!hasAddressSignal(text)) {
            return;
        }
        if (!hasEscape(text)) {
            PersonalData.plainAddresses(text, sink);
            return;
        }
        // Даже на экспорте в одну строку размер временного буфера не зависит от размера файла.
        for (int start = 0; start < text.length(); start += CHUNK) {
            int from = Math.max(0, start - MARGIN);
            int to = Math.min(text.length(), start + CHUNK + MARGIN);
            scanChunk(text.substring(from, to), from, start, sink);
        }
    }

    public static void scanChunk(String raw, int from, int start, Consumer<Address> sink) {
        Matcher separators = SEPARATOR.matcher(raw);
        if (!separators.find()) {
            PersonalData.plainAddresses(raw, address -> emit(address.start() + from, address.end() + from,
                    start, address, sink));
            return;
        }
        int[] offsets = new int[raw.length() + 1];
        StringBuilder plain = new StringBuilder(raw.length());
        int cursor = 0;
        do {
            while (cursor < separators.start()) {
                offsets[plain.length()] = cursor;
                plain.append(raw.charAt(cursor++));
            }
            offsets[plain.length()] = cursor;
            char replacement = separators.start(1) >= 0 ? '@' : separators.start(2) >= 0 ? '.' : '+';
            plain.append(replacement);
            cursor = separators.end();
        } while (separators.find());
        while (cursor < raw.length()) {
            offsets[plain.length()] = cursor;
            plain.append(raw.charAt(cursor++));
        }
        offsets[plain.length()] = cursor;
        PersonalData.plainAddresses(plain.toString(), address -> emit(offsets[address.start()] + from,
                offsets[address.end()] + from, start, address, sink));
    }

    public static void emit(int first, int end, int chunk, Address address, Consumer<Address> sink) {
        if (first >= chunk && first < chunk + CHUNK) {
            sink.accept(new Address(first, end, address.example(), address.service()));
        }
    }

    public static boolean remoteUser(String value, Address address) {
        if (address.start() == 0) {
            return false;
        }
        int offset = Math.max(0, address.start() - 416);
        char before = value.charAt(address.start() - 1);
        if (before == '/') {
            return ORACLE.matcher(value).region(offset, address.start()).find();
        }
        if (before == '"' || before == '\'' || Character.isWhitespace(before)) {
            return REMOTE_COMMAND.matcher(value).region(offset, address.start()).find();
        }
        return false;
    }
}
