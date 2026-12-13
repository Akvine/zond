package ru.akvine.zond.rules.flow;

import java.util.List;
import java.util.Map;

import static ru.akvine.zond.rules.flow.SmtFormula.*;

/** Граница нативного решателя. Запрос и результат не зависят от времени жизни контекста Z3. */
interface SmtBackend extends AutoCloseable {
    record Query(List<Fact> path, Map<Input, IntegralRange> domains, Condition goal) { }
    enum Verdict { ALWAYS, NEVER, UNKNOWN }

    record Proof(Verdict verdict, Map<String, String> example) {
        static final Proof UNKNOWN = new Proof(Verdict.UNKNOWN, Map.of());

        String explanation() {
            if (example.isEmpty()) return "Условие доказано SMT-решателем";
            String values = example.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(e -> e.getKey() + " = " + e.getValue()).collect(java.util.stream.Collectors.joining(", "));
            return "Пример значений на этом пути по модели SMT — " + values;
        }
    }

    Proof classify(Query query);
    @Override void close();
}
