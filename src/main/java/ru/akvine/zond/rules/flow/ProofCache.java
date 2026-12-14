package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtBackend.*;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

import java.util.*;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;

/** Дисковый ключ не зависит от порядка обхода HashMap. Имена входов остаются внутри хеша. */
final class ProofCache {
    private final String key;
    private final List<String> names;
    private final AnalysisRun run;

    public ProofCache(AnalysisRun run, Query query, boolean examples) {
        this.run = run;
        List<String> domains = query.domains().entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue().wide() + ":"
                        + e.getValue().spans())
                .sorted()
                .toList();
        key = MethodStore.hash(
                "jvm-bv-1\n" + examples + "\n" + domains + "\n" + path(query.path()) + "\n" + condition(query.goal()));
        names = examples
                ? query.domains().keySet().stream()
                        .map(i -> i.name() + (i.kind() == Kind.LENGTH ? ".length" : ""))
                        .sorted()
                        .distinct()
                        .toList()
                : List.of();
    }

    private static String condition(Condition c) {
        if (c instanceof Choice choice) {
            return "or(" + path(choice.first()) + "," + path(choice.second()) + ")";
        }
        return c.toString();
    }

    private static String path(List<Fact> facts) {
        return facts.stream()
                .map(f -> condition(f.condition()))
                .sorted()
                .toList()
                .toString();
    }

    public Proof read() {
        String encoded = run.store.proof(key);
        if (encoded == null) {
            return null;
        }
        String[] parts = encoded.split(",", -1);
        if (parts.length != names.size() + 1 || !Set.of("A", "N").contains(parts[0])) {
            return null;
        }
        Map<String, String> values = new TreeMap<>();
        for (int i = 0; i < names.size(); i++) {
            String text = parts[i + 1];
            if (!text.matches("-?[0-9]{1,20}|true|false|null|notnull")) {
                return null;
            }
            values.put(names.get(i), text.equals("notnull") ? "не null" : text);
        }
        run.store.rememberProof(key, encoded);
        run.count("Повторно использовано доказательств SMT");
        return new Proof(parts[0].equals("A") ? Verdict.ALWAYS : Verdict.NEVER, Map.copyOf(values));
    }

    public void write(Proof proof) {
        if (proof.verdict() == Verdict.UNKNOWN || !proof.example().keySet().equals(Set.copyOf(names))) {
            return;
        }
        StringBuilder encoded = new StringBuilder(proof.verdict() == Verdict.ALWAYS ? "A" : "N");
        for (String name : names) {
            String value = proof.example().get(name);
            encoded.append(',').append(value.equals("не null") ? "notnull" : value);
        }
        run.store.rememberProof(key, encoded.toString());
    }
}
