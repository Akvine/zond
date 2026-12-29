package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Состояние в одной точке метода: что известно о каждой локальной переменной, параметре и поле своего
 * объекта. Поле хранится под именем this.имя.
 */
public final class FlowState {
    private final Function<MethodCallExpr, MethodDeclaration> accessorLookup;

    public FlowState() {
        this(call -> null);
    }

    public FlowState(Function<MethodCallExpr, MethodDeclaration> accessorLookup) {
        this.accessorLookup = accessorLookup;
    }

    public MethodDeclaration accessorTarget(MethodCallExpr call) {
        return accessorLookup.apply(call);
    }

    final HeapState heap = new HeapState();
    final PathFacts paths = new PathFacts();
    SmtPath smt = SmtPath.EMPTY;
    LinearDomain linear = LinearDomain.EMPTY;
    final Map<String, Congruence> residues = new HashMap<>();
    Alternatives alternatives = Alternatives.EMPTY;
    final SsaValues versions = new SsaValues();
    private final Map<String, FlowValue> values = new HashMap<>();
    private final List<Correlation> correlations = new ArrayList<>();
    private final ImplicationIndex implications = new ImplicationIndex();
    // Текст выражения -> что о нем известно: после if (user.getName() != null) вызов user.getName() не null
    private final Map<String, Fact> facts = new HashMap<>();

    /**
     * Связь значения с условием: "если condition равно truth, то переменная имеет значение value".
     * Появляется после if, в одной ветке которого переменная получила значение, а в другой осталась null:
     * под тем же условием ниже по коду переменной можно пользоваться без проверки.
     *
     * @param names переменные, от которых зависит условие: после их изменения связь теряет силу
     */
    public record Correlation(String variable, String condition, boolean truth, FlowValue value, Set<String> names) {
        /**
         * @return true, если это связь той же переменной с тем же условием, пусть и с другим описанием значения
         */
        public boolean isSameLink(Correlation other) {
            return variable.equals(other.variable) && condition.equals(other.condition) && truth == other.truth;
        }
    }

    /**
     * Известное о выражении, которое не является переменной: вызове или обращении к полю
     *
     * @param names переменные в выражении: после их изменения факт теряет силу
     */
    public record Fact(FlowValue value, Set<String> names, boolean retainedOnCall) {
        public Fact(FlowValue value, Set<String> names) {
            this(value, names, false);
        }
    }

    /**
     * Связь: "если variable равна null (либо не равна), то target имеет значение value". Условием может быть
     * и выражение с булевым результатом (errors.isEmpty()): тогда variable - его текст с пометкой
     *
     * @param whenNull true - связь действует, когда variable равна null (выражение истинно); false - наоборот
     */
    public record Implication(String variable, boolean whenNull, String target, FlowValue value) {
        /**
         * @return true, если это следствие для той же пары переменных и того же случая
         */
        public boolean isSameLink(Implication other) {
            return variable.equals(other.variable) && whenNull == other.whenNull && target.equals(other.target);
        }
    }

    // Связей между переменными одного метода много не бывает; предел - защита от разрастания
    private static final int MAX_IMPLICATIONS = 64;
    // Пометка в Implication.variable: условие связи - не переменная, а выражение с известным значением
    private static final String FACT = "?";
    private static final String THIS = "this.";
    private static final String READ_COPY = "#copy";

    public FlowState copy() {
        FlowState copy = new FlowState(accessorLookup);
        copy.values.putAll(values);
        copy.paths.adopt(paths);
        copy.linear = linear;
        copy.residues.putAll(residues);
        copy.alternatives = alternatives;
        copy.smt = smt;
        copy.versions.adopt(versions);
        copy.heap.adopt(heap);
        copy.correlations.addAll(correlations);
        copy.facts.putAll(facts);
        copy.implications.adopt(implications);
        return copy;
    }

    /**
     * Принимает все, что известно в другом состоянии, оставаясь тем же объектом
     */
    public void adopt(FlowState other) {
        if (other == this) {
            return;
        }
        values.clear();
        values.putAll(other.values);
        paths.adopt(other.paths);
        linear = other.linear;
        residues.clear();
        residues.putAll(other.residues);
        alternatives = other.alternatives;
        smt = other.smt;
        versions.adopt(other.versions);
        heap.adopt(other.heap);
        correlations.clear();
        correlations.addAll(other.correlations);
        facts.clear();
        facts.putAll(other.facts);
        implications.adopt(other.implications);
    }

    // Учитываем только состояние своего объекта. Номера параметров и узлы вызывающего
    // не должны попасть в сводку вызываемого метода.
    public void copyFieldFacts(
            MethodDeclaration target, Map<String, FlowValue> fields, Map<String, Fact> observations) {
        values.forEach((name, value) -> {
            if (!name.startsWith(THIS) || value.isNotNull() && value.origin() instanceof VariableDeclarator) {
                return;
            }
            if (value.numeric() ? value.isBounded() : value.isNull() || value.isNotNull()) {
                fields.put(name, CallContext.plain(value));
            }
        });
        facts.forEach((expression, fact) -> {
            boolean fieldsOnly = !fact.names().isEmpty()
                    && fact.names().stream().allMatch(name -> {
                        String bare = name.startsWith(THIS) ? name.substring(THIS.length()) : name;
                        return !values.containsKey(bare)
                                && values.containsKey(THIS + bare)
                                && target.getParameterByName(bare).isEmpty();
                    });
            if (fieldsOnly) {
                observations.put(expression, new Fact(CallContext.plain(fact.value()), Set.copyOf(fact.names()), fact.retainedOnCall()));
            }
        });
    }

    /**
     * @return значение переменной либо null, если такой локальной переменной нет
     */
    public FlowValue get(String name) {
        return values.get(name);
    }

    public void selectAlternatives() {
        alternatives = alternatives.restrict(values);
    }

    public boolean assumeAlternative(SmtFormula.Comparison test) {
        Alternatives selected = alternatives.restrict(values, test);
        if (selected == null) {
            return false;
        }
        alternatives = selected;
        return true;
    }

    public boolean has(String name) {
        return values.containsKey(name);
    }

    public Set<String> names() {
        return values.keySet();
    }

    public boolean propagateBounds() {
        if (!paths.propagate(values)) {
            return false;
        }
        if (linear.rows().isEmpty() && residues.isEmpty()) {
            return true;
        }
        for (int pass = 0; pass < 2; pass++) {
            if (!linear.reduce(this)) {
                return false;
            }
            for (Entry<String, Congruence> item : residues.entrySet()) {
                FlowValue current = values.get(item.getKey());
                if (current == null || !current.numeric()) {
                    continue;
                }
                IntegralRange range = item.getValue().intersect(current.range());
                if (range == null) {
                    return false;
                }
                if (!current.range().equals(range)) {
                    refine(item.getKey(), current.withRange(range));
                }
            }
        }
        return true;
    }

    /**
     * Переменной присвоено новое значение: все, что было связано с прежним, больше не действует
     */
    public void assign(String name, FlowValue value) {
        values.put(name, value);
        paths.forget(name);
        smt = smt.forget(name);
        versions.forget(name);
        linear = linear.forget(name);
        residues.remove(name);
        alternatives = alternatives.forget(name);
        heap.detach(name);
        if (!correlations.isEmpty()) {
            correlations.removeIf(correlation ->
                    correlation.variable().equals(name) || correlation.names().contains(name));
        }
        // При инициализации полей обычно ещё нет зависимых наблюдений.
        // Если проверка параметра уже добавила факт, обычная инвалидация всё ещё нужна.
        if (facts.isEmpty() && implications.isEmpty()) {
            return;
        }
        facts.values().removeIf(fact -> fact.names().contains(name));
        implications.removeIf(implication ->
                implication.variable().equals(name) || implication.target().equals(name));
        removeObservations(name);
        if (name.startsWith(THIS)) {
            removeObservations(name.substring(THIS.length()));
        }
    }

    public boolean hasFacts() {
        return !facts.isEmpty();
    }

    /**
     * @return известное о выражении с таким текстом либо null
     */
    public FlowValue fact(String expression) {
        Fact fact = facts.get(expression);
        return fact == null ? null : fact.value();
    }

    /**
     * Связь между чтением и его локальной копией исчезает при записи в получатель (префикс выражения)
     * или при смене переменной (names). При слиянии ветвей сохраняются только одинаковые связи.
     */
    public void rememberReadCopy(String expression, String variable) {
        learn(expression + READ_COPY, FlowValue.unknown(), Set.of(variable));
    }

    public FlowValue readCopy(String expression) {
        Fact copy = facts.get(expression + READ_COPY);
        return copy == null || copy.names().size() != 1 ? null : values.get(copy.names().iterator().next());
    }

    /** Доказана неизменность ссылки в поле. Присваивание самой переменной по-прежнему отменяет этот факт. */
    public void learnFinalRead(String expression, FlowValue value, String receiver) {
        rememberRead(expression, value, Set.of(receiver));
    }

    /** История чтения сохраняется при вызове, пока не подменён получатель. */
    public void rememberRead(String expression, FlowValue value, Set<String> names) {
        facts.put(expression, new Fact(value, names, true));
    }

    public void learn(String expression, FlowValue value, Set<String> names) {
        facts.put(expression, new Fact(value, names));
        if (!value.isConstant(0) && !value.isConstant(1)) {
            return;
        }
        // Стало известно, истинно ли выражение (errors.isEmpty()): применяем все, что из этого следует
        if (implications.isEmpty()) {
            return;
        }
        for (Implication implication : implications.forVariable(FACT + expression)) {
            if (implication.whenNull() == value.isConstant(1)
                    && values.containsKey(implication.target())) {
                values.put(implication.target(), implication.value());
            }
        }
    }

    /**
     * Объект изменили либо отдали в другой метод: все, что было известно о его методах, больше не действует
     *
     * @param receiver как объект записан в коде: errors, this.items
     */
    public void forgetFactsOf(String receiver) {
        forgetFactsOf(receiver, Set.of());
    }

    public void forgetFactsOf(String receiver, Set<String> pendingWrites) {
        String key = !values.containsKey(receiver) && values.containsKey(THIS + receiver) ? THIS + receiver : receiver;
        forgetObservations(key, true);
        heap.invalidate(key, pendingWrites);
    }

    public void forgetObservations(String name) {
        forgetObservations(name, false);
    }

    public void forgetObservations(String name, boolean includeDescendants) {
        if (facts.isEmpty() && implications.isEmpty()) {
            return;
        }
        for (String alias : heap.observers(name, includeDescendants)) {
            removeObservations(alias);
            if (alias.startsWith(THIS)) {
                removeObservations(alias.substring(THIS.length()));
            }
        }
    }

    private void removeObservations(String receiver) {
        String prefix = receiver + ".";
        facts.entrySet().removeIf(entry -> !entry.getValue().retainedOnCall() && entry.getKey().startsWith(prefix));
        implications.removeIf(implication -> implication.variable().startsWith(FACT + prefix));
    }

    /**
     * О значении переменной стало известно больше, само значение не менялось
     */
    public void refine(String name, FlowValue value) {
        values.put(name, value);
        if (!value.numeric() && (value.isNull() || value.isNotNull())) {
            for (String alias : heap.aliases(name, true)) {
                if (!alias.equals(name) && values.containsKey(alias)) {
                    values.put(alias, values.get(alias).withNullnessOf(value));
                }
            }
        }
        if (!value.isNull() && !value.isNotNull()) {
            return;
        }
        // Стало известно, null переменная или нет: применяем все, что из этого следует для других
        for (Implication implication : implications.forVariable(name)) {
            if (implication.whenNull() == value.isNull()
                    && values.containsKey(implication.target())
                    && !isDefinite(values.get(implication.target()))) {
                values.put(implication.target(), implication.value());
            }
        }
    }

    public void correlate(Correlation correlation) {
        if (correlations.size() < MAX_IMPLICATIONS) {
            correlations.add(correlation);
        }
    }

    /**
     * Копия локального флага получает снимок его следствий. Дальнейшая запись в сам флаг
     * не меняет копию, а запись в проверенную переменную отменяет оба следствия через assign.
     */
    public void copyFlag(String source, String destination) {
        if (source.equals(destination) || source.startsWith(THIS) || destination.startsWith(THIS)) {
            return;
        }
        paths.copyFlag(source, destination);
        int originalSize = correlations.size();
        for (int i = 0; i < originalSize && correlations.size() < MAX_IMPLICATIONS; i++) {
            Correlation fact = correlations.get(i);
            if (source.equals(fact.condition()) && !destination.equals(fact.variable())
                    && fact.names().size() == 1 && fact.names().contains(source)) {
                correlate(new Correlation(fact.variable(), destination, fact.truth(), fact.value(), Set.of(destination)));
            }
        }
    }

    public boolean hasCorrelations() {
        return !correlations.isEmpty();
    }

    /**
     * Условие с таким текстом оказалось истинным либо ложным: применяем связанные с ним значения
     */
    public void applyCondition(String condition, boolean truth) {
        for (Correlation correlation : correlations) {
            if (correlation.truth() == truth
                    && correlation.condition().equals(condition)
                    && values.containsKey(correlation.variable())) {
                values.put(correlation.variable(), correlation.value());
            }
        }
    }

    /**
     * Переменные могли измениться неизвестно сколько раз (в цикле, в блоке try): забываем о них все.
     *
     * @param keepNull   true - переменная, равная null, остается "возможно null": присваивание могло
     *                   и не выполниться (исключение в try до него)
     * @param primitiveTypes типы переменных, чьи допустимые границы известны и после изменения
     */
    public void forget(Set<String> names, boolean keepNull, Map<String, String> primitiveTypes) {
        for (String name : names) {
            FlowValue value = values.get(name);
            if (value == null) {
                continue;
            }
            String type = primitiveTypes.get(name);
            FlowValue forgotten = type == null
                    ? FlowValue.unknown()
                    : FloatingValue.supports(type)
                            ? FlowValue.floating(FloatingValue.unknown(type))
                            : FlowValue.number(IntegralRange.type(type));
            assign(name, keepNull && value.isNullish() ? value.join(forgotten) : forgotten);
        }
    }

    /**
     * @return true, если о переменных известно то же самое; причины и места в коде не сравниваются
     */
    public boolean sameAs(FlowState other) {
        // Известное о выражениях тоже часть состояния: без него условие в теле цикла вычислится иначе
        if (!values.keySet().equals(other.values.keySet())
                || !facts.equals(other.facts)
                || !paths.sameAs(other.paths)
                || !heap.sameAs(other.heap)
                || !smt.equals(other.smt)
                || !linear.equals(other.linear)
                || !alternatives.equals(other.alternatives)
                || !residues.equals(other.residues)
                || !versions.sameAs(other.versions)) {
            return false;
        }
        for (Map.Entry<String, FlowValue> entry : values.entrySet()) {
            FlowValue mine = entry.getValue();
            FlowValue theirs = other.values.get(entry.getKey());
            boolean isSame = mine.nullness() == theirs.nullness()
                    && Objects.equals(mine.range(), theirs.range())
                    && Objects.equals(mine.fp(), theirs.fp())
                    && mine.length() == theirs.length()
                    && mine.param() == theirs.param();
            if (!isSame) {
                return false;
            }
        }
        return true;
    }

    /**
     * Состояние в начале цикла после очередного прохода: слияние прежнего с новым. Граница числа, которая
     * сдвинулась, сразу отодвигается до предела - иначе счетчик цикла рос бы по единице без конца
     */
    public FlowState widenedBy(
            FlowState next, Map<String, String> primitiveTypes, java.util.NavigableSet<Long> thresholds) {
        FlowState joined = join(copy(), next).copy();
        joined.alternatives = Alternatives.EMPTY;
        joined.heap.widen(heap);
        joined.smt = smt.join(next.smt, false);
        for (Map.Entry<String, FlowValue> entry : joined.values.entrySet()) {
            FlowValue before = values.get(entry.getKey());
            FlowValue after = entry.getValue();
            if (before != null && before.numeric() && after.numeric()) {
                IntegralRange widened = before.range().widen(after.range());
                if (!thresholds.isEmpty() && !widened.equals(after.range())) {
                    Long low = thresholds.floor(after.min()), high = thresholds.ceiling(after.max());
                    widened = IntegralRange.of(
                            low == null ? widened.min() : Math.max(low, widened.min()),
                            high == null ? widened.max() : Math.min(high, widened.max()),
                            widened.wide());
                }
                String type = primitiveTypes.get(entry.getKey());
                if (type != null && !widened.equals(after.range())) {
                    IntegralRange withinType = widened.intersect(IntegralRange.type(type));
                    if (withinType != null) {
                        widened = withinType;
                    }
                }
                if (!widened.equals(after.range())) {
                    joined.paths.forget(entry.getKey());
                    joined.smt = joined.smt.forget(entry.getKey());
                    joined.versions.forget(entry.getKey());
                    entry.setValue(after.withRange(widened));
                }
            }
        }
        return joined;
    }

    public void narrowLoop(FlowState initial, FlowState back) {
        for (Entry<String, FlowValue> pair : values.entrySet()) {
            String name = pair.getKey();
            FlowValue start = initial.get(name);
            FlowValue end = back.get(name);
            FlowValue current = pair.getValue();
            if (start == null || end == null || !current.numeric() || !start.numeric() || !end.numeric()) {
                continue;
            }
            FlowValue combined = start.join(end);
            if (!combined.numeric()) {
                continue;
            }
            IntegralRange range = current.range().intersect(combined.range());
            if (range != null && !range.equals(current.range())) {
                pair.setValue(current.withRange(range));
            }
        }
    }

    /**
     * @return состояние после слияния двух путей; null означает путь, по которому выполнение не идет
     */
    public static FlowState join(FlowState first, FlowState second) {
        if (first == null) {
            return second;
        }
        if (second == null || first == second) {
            return first;
        }
        FlowState joined = new FlowState(first.accessorLookup);
        first.values.forEach((name, value) -> {
            FlowValue other = second.values.get(name);
            joined.values.put(name, other == null ? value : value.join(other));
        });
        second.values.forEach(joined.values::putIfAbsent);
        first.facts.forEach((expression, fact) -> {
            if (fact.equals(second.facts.get(expression))) {
                joined.facts.put(expression, fact);
            }
        });
        for (Correlation correlation : first.correlations) {
            // Та же связь на обоих путях, пусть и найденная в разных местах кода, остается связью
            second.correlations.stream()
                    .filter(correlation::isSameLink)
                    .findFirst()
                    .ifPresent(other -> joined.keep(
                            correlation.equals(other)
                                    ? correlation
                                    : new Correlation(
                                            correlation.variable(),
                                            correlation.condition(),
                                            correlation.truth(),
                                            correlation.value().join(other.value()),
                                            correlation.names())));
        }
        for (Implication implication : first.implications.all()) {
            // То же следствие на обоих путях остается следствием, даже если значение описано по-разному
            Implication other = second.implications.matching(implication);
            if (other != null) {
                joined.implications.put(implication.equals(other) ? implication : new Implication(
                        implication.variable(), implication.whenNull(), implication.target(),
                        implication.value().join(other.value())));
            }
        }
        keepSettled(first, second, joined);
        keepSettled(second, first, joined);
        relate(first, second, joined);
        relateFlags(first, second, joined);
        relateFlags(second, first, joined);
        joined.heap.join(first.heap, second.heap);
        joined.paths.join(first.paths, second.paths, first.values, second.values);
        joined.smt = first.smt.join(second.smt, true);
        joined.versions.join(first.versions, second.versions);
        joined.linear = first.linear.join(second.linear);
        first.residues.forEach((key, a) -> {
            if (second.residues.containsKey(key)) {
                a.join(second.residues.get(key)).store(key, joined);
            }
        });
        joined.alternatives = Alternatives.merge(first, second);
        return joined;
    }

    // На одном пути флаг равен false и переменная null, на другом переменная получила значение. Значит, там,
    // где флаг истинен, пришли вторым путем и переменная не null: inLiteral = true; buffer = new StringBuilder()
    // в одной ветке switch и нетронутые false и null в остальных
    private static void relateFlags(FlowState unset, FlowState set, FlowState joined) {
        for (Map.Entry<String, FlowValue> entry : unset.values.entrySet()) {
            String flag = entry.getKey();
            FlowValue here = entry.getValue();
            FlowValue there = set.values.get(flag);
            boolean isFlag = (here.isConstant(0) || here.isConstant(1))
                    && there != null
                    && there.numeric()
                    && there.min() >= 0
                    && there.max() <= 1
                    && !there.isConstant(here.min());
            if (!isFlag) {
                continue;
            }
            for (Map.Entry<String, FlowValue> other : unset.values.entrySet()) {
                FlowValue assigned = set.values.get(other.getKey());
                if (other.getValue().isNull() && assigned != null && !assigned.isNullish() && !assigned.numeric()) {
                    joined.keep(new Correlation(other.getKey(), flag, here.isConstant(0), assigned, Set.of(flag)));
                }
            }
        }
    }

    // Связь известна только на одном пути, но другому она не противоречит: там переменная и так не null
    // либо условие связи заведомо не выполняется. Без этого связь, найденная в теле цикла, пропадала бы при
    // слиянии с состоянием перед циклом: head = null; tail = null; while (...) { if (head == null) head = node;
    // else tail.next = node; tail = node; } - во второй итерации tail уже не null, раз не null head
    private static void keepSettled(FlowState source, FlowState other, FlowState joined) {
        for (Correlation correlation : source.correlations) {
            FlowValue there = other.values.get(correlation.variable());
            if (there == null || other.correlations.stream().anyMatch(correlation::isSameLink)) {
                continue;
            }
            if (!there.isNullish()) {
                joined.keep(new Correlation(
                        correlation.variable(),
                        correlation.condition(),
                        correlation.truth(),
                        correlation.value().join(there),
                        correlation.names()));
            } else if (isFlagOpposite(correlation, other)) {
                joined.keep(correlation);
            }
        }
        for (Implication implication : source.implications.all()) {
            FlowValue target = other.values.get(implication.target());
            if (target == null
                    || other.implications.matching(implication) != null
                    || joined.implications.size() >= MAX_IMPLICATIONS) {
                continue;
            }
            Boolean subject = implication.variable().startsWith(FACT)
                    ? definiteTruth(other.fact(implication.variable().substring(FACT.length())))
                    : definiteSubject(other.values.get(implication.variable()));
            Boolean expected = definiteNull(implication.value());
            if (subject != null && subject != implication.whenNull()) {
                joined.imply(implication);
            } else if (expected != null && expected.equals(definiteNull(target))) {
                joined.imply(new Implication(
                        implication.variable(),
                        implication.whenNull(),
                        implication.target(),
                        implication.value().join(target)));
            }
        }
    }

    private void keep(Correlation correlation) {
        correlations.removeIf(correlation::isSameLink);
        correlations.add(correlation);
    }

    // Условие связи - флаг, и на этом пути он имеет обратное значение: связь здесь ни к чему не обязывает
    private static boolean isFlagOpposite(Correlation correlation, FlowState state) {
        FlowValue flag = state.values.get(correlation.condition());
        return flag != null && (flag.isConstant(0) || flag.isConstant(1)) && flag.isConstant(1) != correlation.truth();
    }

    private static Boolean definiteSubject(FlowValue value) {
        return value == null ? null : definiteNull(value);
    }

    // Два пути сошлись, и на одном переменная точно null, а на другом точно нет. Значит, проверив ее ниже,
    // мы узнаем, каким путем пришли, - а с ним и то, что на этом пути было известно об остальных переменных.
    // Так понимается код: if (a == null && b == null) return; if (a == null) b.use();
    private static void relate(FlowState first, FlowState second, FlowState joined) {
        // Условие связи - переменная: на одном пути она точно null либо точно не null
        for (Map.Entry<String, FlowValue> entry : first.values.entrySet()) {
            FlowValue inSecond = second.values.get(entry.getKey());
            if (inSecond != null) {
                relate(entry.getKey(), definiteNull(entry.getValue()), definiteNull(inSecond), first, second, joined);
            }
        }
        // Условие связи - выражение: на одном пути errors.isEmpty() точно истинно либо точно ложно
        Set<String> expressions = new java.util.HashSet<>(first.facts.keySet());
        expressions.addAll(second.facts.keySet());
        for (String expression : expressions) {
            relate(
                    FACT + expression,
                    definiteTruth(first.fact(expression)),
                    definiteTruth(second.fact(expression)),
                    first,
                    second,
                    joined);
        }
    }

    /**
     * @param inFirst  что известно о условии на первом пути: TRUE (null / истинно), FALSE либо null - неизвестно
     * @param inSecond то же на втором пути
     */
    private static void relate(
            String subject, Boolean inFirst, Boolean inSecond, FlowState first, FlowState second, FlowState joined) {
        boolean distinguishes = inFirst != null && inSecond != null && !inFirst.equals(inSecond);
        boolean onlyFirstKnown = inFirst != null && inSecond == null;
        boolean onlySecondKnown = inFirst == null && inSecond != null;
        if (!distinguishes && !onlyFirstKnown && !onlySecondKnown) {
            return;
        }
        for (Map.Entry<String, FlowValue> other : first.values.entrySet()) {
            String target = other.getKey();
            FlowValue targetInSecond = second.values.get(target);
            boolean differs = targetInSecond != null && other.getValue().nullness() != targetInSecond.nullness();
            if (target.equals(subject) || !differs || joined.implications.size() >= MAX_IMPLICATIONS) {
                continue;
            }
            if (distinguishes) {
                joined.imply(new Implication(subject, inFirst, target, other.getValue()));
                joined.imply(new Implication(subject, inSecond, target, targetInSecond));
            } else if (onlyFirstKnown) {
                // Условие приняло другое значение, чем на первом пути, - значит, пришли вторым
                joined.imply(new Implication(subject, !inFirst, target, targetInSecond));
            } else {
                joined.imply(new Implication(subject, !inSecond, target, other.getValue()));
            }
        }
    }

    // Прямая проверка значения важнее вывода из связи: связь строится по путям, а проверка - факт
    private static boolean isDefinite(FlowValue value) {
        return definiteNull(value) != null;
    }

    private static Boolean definiteNull(FlowValue value) {
        if (value.isNull()) {
            return Boolean.TRUE;
        }
        return value.isNotNull() ? Boolean.FALSE : null;
    }

    private static Boolean definiteTruth(FlowValue value) {
        if (value == null) {
            return null;
        }
        if (value.isConstant(1)) {
            return Boolean.TRUE;
        }
        return value.isConstant(0) ? Boolean.FALSE : null;
    }

    /**
     * x = cond ? null : value: когда станет известно, истинно ли условие (выражение с булевым результатом),
     * станет известно и значение x
     *
     * @param truth при каком значении условия x получает value
     */
    public void implyByCondition(String condition, boolean truth, String target, FlowValue value) {
        imply(new Implication(FACT + condition, truth, target, value));
    }

    private void imply(Implication implication) {
        // Прежнее следствие для той же пары и того же случая заменяется новым. Но точное следствие (значение
        // null либо не null), верное на обоих путях, не уступает догадке "может быть null", собранной из их слияния
        if (!isDefinite(implication.value())) {
            Implication previous = implications.matching(implication);
            if (previous != null && isDefinite(previous.value())) {
                return;
            }
        }
        implications.put(implication);
    }
}
