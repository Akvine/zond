package ru.akvine.zond.models;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public record ScanInsights(List<String> summary, Map<Violation, Detail> details, List<String> absent, boolean partial) {
    public ScanInsights(List<String> summary, Map<Violation, Detail> details, List<String> absent) {
        this(summary, details, absent, false);
    }

    public static final ScanInsights EMPTY = new ScanInsights(List.of(), Map.of(), List.of());

    public ScanInsights withSummary(List<String> extra) {
        return new ScanInsights(Stream.concat(summary.stream(), extra.stream()).toList(), details, absent, partial);
    }

    public record Detail(String fingerprint, String state, String group, String reason, String suggestion) {
        public String describe(boolean confidence) {
            StringBuilder text = new StringBuilder();
            if (!state.isEmpty()) {
                text.append(state.equals("new") ? " Новая." : " Известная.");
            }
            if (!group.isEmpty()) {
                text.append(" Общая причина ").append(group).append('.');
            }
            if (confidence && !reason.isEmpty()) {
                text.append(' ').append(reason);
            }
            if (!suggestion.isEmpty()) {
                text.append(' ').append(suggestion);
            }
            return text.toString();
        }
    }

    public String extra(Violation violation, boolean confidence) {
        Detail detail = details.get(violation);
        return detail == null ? "" : detail.describe(confidence);
    }
}
