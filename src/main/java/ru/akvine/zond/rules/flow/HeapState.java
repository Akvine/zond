package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;

/**
 * Идентичность объекта отделена от имени ссылки и его текущего состояния. Ветви разделяют
 * неизменяемые снимки. Через неоднозначную ссылку возможна только слабая запись.
 */
final class HeapState {
    private static final int MAX_TARGETS = 12;
    static final int MAX_PROPERTIES = 64;
    private static final String VIEW_SOURCE = "#view";
    private static final int VIEW_DEPTH_LIMIT = 6;

    public static final class Ref {
        final String type;
        final int parameter;
        boolean fresh;

        public Ref(String type, int parameter) {
            this.type = type;
            this.parameter = parameter;
        }
    }

    // У ячейки массива и поля может быть скалярное значение и ссылка на другой объект.
    public record Cell(FlowValue value, SmtFormula.Term term, Set<Ref> targets) {
        public static Cell scalar(FlowValue value) {
            return new Cell(value, null, Set.of());
        }

        public Cell merge(Cell other) {
            Set<Ref> union = targets;
            if (!targets.equals(other.targets)) {
                HashSet<HeapState.Ref> all = new HashSet<>(targets);
                all.addAll(other.targets);
                if (targets.isEmpty() || other.targets.isEmpty()) {
                    all.add(new Ref(null, -1));
                }
                union = all.size() <= MAX_TARGETS ? Set.copyOf(all) : Set.of();
            }
            return new Cell(value.join(other.value), Objects.equals(term, other.term) ? term : null, union);
        }
    }

    private record Data(Map<String, Cell> properties, Sequence sequence) {
        static final Data EMPTY = new Data(Map.of(), null);

        public Data merge(Data other) {
            if (this == other) {
                return this;
            }
            Map<String, Cell> common = new HashMap<>();
            properties.forEach((name, value) -> {
                Cell right = other.properties.get(name);
                if (right != null) {
                    common.put(name, value.merge(right));
                }
            });
            return new Data(Map.copyOf(common), Objects.equals(sequence, other.sequence) ? sequence : null);
        }
    }

    private final Map<String, Set<Ref>> points = new HashMap<>();
    private final Map<Ref, Data> objects = new HashMap<>();
    private final Map<Integer, Ref> parameters = new HashMap<>();
    private boolean linked;
    private ReferenceConstraints constraints = ReferenceConstraints.EMPTY;
    private final Set<Integer> changed = new HashSet<>();
    private final Set<Ref> escaped = new HashSet<>();
    private ResourceLifecycle resources = ResourceLifecycle.EMPTY;

    public void closeResource(String name, String declaredType, Node origin) {
        Set<Ref> targets = ensure(name);
        ResourceLifecycle next = resources.close(targets, declaredType, origin);
        if (next != resources) {
            resources = next;
            targets.forEach(this::markChanged);
        }
    }

    public Set<Integer> closedParameters() {
        if (!hasClosedResources() || parameters.isEmpty()) {
            return Set.of();
        }
        Set<Integer> result = new HashSet<>();
        parameters.forEach((index, ref) -> {
            if (resources.closed().containsKey(ref)) {
                result.add(index);
            }
        });
        return Set.copyOf(result);
    }

    public boolean hasClosedResources() {
        return !resources.closed().isEmpty();
    }

    public void assumeClosed(String name, String declaredType, Node guard) {
        resources = resources.close(ensure(name), declaredType, guard);
    }

    public void reopenResource(String name) {
        resources = resources.reopen(resolve(name));
    }

    public ResourceLifecycle.Closure firstUseAfterClose(String name) {
        Set<Ref> targets = resolve(name);
        ResourceLifecycle.Closure violation = resources.violation(targets);
        if (violation != null && targets.size() == 1) {
            resources = resources.reported(targets.iterator().next());
        }
        return violation;
    }

    public void escape(String name) {
        escaped.addAll(reachable(resolve(name)));
    }

    public Set<String> invalidateEscaped() {
        if (escaped.isEmpty()) {
            return Set.of();
        }
        Set<Ref> changed = reachable(escaped);
        Set<String> names = new HashSet<>();
        points.forEach((name, refs) -> {
            if (!java.util.Collections.disjoint(changed, refs)) {
                names.add(name);
            }
        });
        for (HeapState.Ref ref : changed) {
            markChanged(ref);
            objects.remove(ref);
        }
        return names;
    }

    public boolean choice(String name, String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        Set<HeapState.Ref> a = resolve(left);
        Set<HeapState.Ref> b = resolve(right);
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        Set<Ref> union = new HashSet<>(a);
        union.addAll(b);
        if (union.size() > MAX_TARGETS) {
            invalidate(left);
            invalidate(right);
            return false;
        }
        points.put(name, Set.copyOf(union));
        return true;
    }

    public void adopt(HeapState source) {
        resources = source.resources;
        constraints = source.constraints;
        escaped.clear();
        escaped.addAll(source.escaped);
        linked = source.linked;
        points.clear();
        points.putAll(source.points);
        objects.clear();
        objects.putAll(source.objects);
        parameters.clear();
        parameters.putAll(source.parameters);
        changed.clear();
        changed.addAll(source.changed);
    }

    public void allocate(String name, String type, int parameter, Sequence sequence) {
        Ref ref = new Ref(type, parameter);
        points.put(name, Set.of(ref));
        if (sequence != null) {
            objects.put(ref, new Data(Map.of(), sequence));
        }
        if (parameter >= 0) {
            parameters.put(parameter, ref);
        }
    }

    public void fresh(String name) {
        Set<Ref> refs = points.get(name);
        if (refs != null && refs.size() == 1) {
            refs.iterator().next().fresh = true;
        }
    }

    // На ветви a == b переносим тождество и на сохранённые ссылки, включая рёбра полей.
    public boolean same(String a, String b) {
        Set<Ref> first = resolve(a);
        Set<Ref> second = resolve(b);
        return !first.isEmpty() && first.size() == 1 && first.equals(second);
    }

    public String tracked(String name) {
        return name != null && !resolve(name).isEmpty() ? name : null;
    }

    public boolean assumeSame(String a, String b) {
        Set<HeapState.Ref> left = ensure(a);
        Set<HeapState.Ref> right = ensure(b);
        if (left.size() != 1 || right.size() != 1) {
            if (!left.isEmpty() && !right.isEmpty()
                    && left.stream().allMatch(ref -> ref.fresh)
                    && right.stream().allMatch(ref -> ref.fresh)) {
                Set<Ref> common = new HashSet<>(left);
                common.retainAll(right);
                if (common.isEmpty()) {
                    return false;
                }
                // Только локальные имена. Для пути через поле нужно сузить ребро,
                // иначе следующая замена родителя не разорвёт сохранённую связь.
                points.replace(a, Set.copyOf(common));
                points.replace(b, Set.copyOf(common));
            }
            return true;
        }
        Ref x = left.iterator().next(), y = right.iterator().next();
        if (x == y) {
            return true;
        }
        if (constraints.distinct(x, y)) {
            return false;
        }
        Data l = objects.getOrDefault(x, Data.EMPTY), r = objects.getOrDefault(y, Data.EMPTY);
        Map<String, Cell> cells = new HashMap<>(l.properties);
        r.properties.forEach((key, value) -> cells.merge(key, value, Cell::merge));
        objects.put(x, new Data(Map.copyOf(cells), Objects.equals(l.sequence, r.sequence) ? l.sequence : null));
        objects.remove(y);
        resources = resources.substitute(y, x);
        constraints = constraints.replace(y, x);
        if (escaped.remove(y)) {
            escaped.add(x);
        }
        points.replaceAll((key, refs) -> replace(refs, y, x));
        parameters.replaceAll((index, ref) -> ref == y ? x : ref);
        linked = true;
        objects.replaceAll((ref, data) -> {
            if (data.properties.values().stream().noneMatch(c -> c.targets.contains(y))) {
                return data;
            }
            HashMap<String, HeapState.Cell> properties = new HashMap<>(data.properties);
            properties.replaceAll((field, cell) -> new Cell(cell.value, cell.term, replace(cell.targets, y, x)));
            return new Data(Map.copyOf(properties), data.sequence);
        });
        return true;
    }

    // На ветви x != a из x ∈ {a, b} исключается a. Если остаётся одна
    // возможная цель, следующая запись меняет только её и становится сильной.
    public void assumeDistinct(String first, String second) {
        Set<Ref> left = resolve(first);
        Set<Ref> right = resolve(second);
        if (left.size() == 1 && right.size() == 1) {
            constraints = constraints.separate(left.iterator().next(), right.iterator().next());
        } else if (left.size() == 1 && right.size() > 1) {
            excludeTarget(second, right, left.iterator().next());
        } else if (right.size() == 1 && left.size() > 1) {
            excludeTarget(first, left, right.iterator().next());
        }
    }

    public void excludeTarget(String name, Set<Ref> choices, Ref excluded) {
        if (!excluded.fresh || !choices.contains(excluded) || !points.containsKey(name)) {
            return;
        }
        Set<Ref> remaining = new HashSet<>(choices);
        remaining.remove(excluded);
        points.put(name, Set.copyOf(remaining));
    }

    private Set<Ref> replace(Set<Ref> refs, Ref from, Ref to) {
        if (!refs.contains(from)) {
            return refs;
        }
        HashSet<HeapState.Ref> result = new HashSet<>(refs);
        result.remove(from);
        result.add(to);
        return Set.copyOf(result);
    }

    public void detach(String name) {
        points.remove(name);
    }

    // Путь через поля разрешаем заново при каждом чтении. Сохранённая ранее ссылка
    // при замене промежуточного поля продолжит указывать на прежний объект.
    private Set<Ref> resolve(String path) {
        Set<Ref> direct = points.get(path);
        if (direct != null) {
            return direct;
        }
        int split = path.lastIndexOf('.');
        if (split < 0 || split == 4 && path.startsWith("this.")) {
            return Set.of();
        }
        Cell cell = read(path.substring(0, split), path.substring(split + 1));
        return cell == null ? Set.of() : cell.targets;
    }

    private Set<Ref> ensure(String name) {
        Set<Ref> refs = resolve(name);
        if (!refs.isEmpty()) {
            return refs;
        }
        int split = name.lastIndexOf('.');
        if (split < 0 || split == 4 && name.startsWith("this.")) {
            return points.computeIfAbsent(name, ignored -> Set.of(new Ref(null, -1)));
        }
        String parent = name.substring(0, split);
        String field = name.substring(split + 1);
        Set<Ref> owners = ensure(parent);
        if (owners.size() != 1) {
            return Set.of();
        }
        Set<HeapState.Ref> child = Set.of(new Ref(null, -1));
        FlowValue value = property(parent, field);
        put(owners, field, new Cell(value == null ? FlowValue.unknown() : value, null, child), false);
        return resolve(name);
    }

    public void alias(String name, String source) {
        Set<Ref> refs = ensure(source);
        if (!refs.isEmpty()) {
            points.put(name, refs);
        }
    }

    public Set<String> aliases(String name, boolean definite) {
        Set<Ref> refs = resolve(name);
        if (refs.isEmpty() || definite && refs.size() != 1) {
            return Set.of(name);
        }
        Set<String> names = new HashSet<>();
        if (refs.size() == 1) {
            Ref ref = refs.iterator().next();
            points.forEach((key, others) -> {
                if ((!definite || others.size() == 1) && others.contains(ref)) {
                    names.add(key);
                }
            });
        } else {
            points.forEach((key, others) -> {
                if (!java.util.Collections.disjoint(others, refs)) {
                    names.add(key);
                }
            });
        }
        return names;
    }

    /**
     * Наблюдение holder.session().value() зависит и от holder, и от ссылки на его session.
     * При записи через любой псевдоним отыскиваем владельцев изменённых объектов. Обратные
     * рёбра живут только на время запроса, циклы в куче не порождают повторные обходы.
     */
    public Set<String> observers(String name, boolean includeDescendants) {
        if (!linked) {
            return aliases(name, false);
        }
        Set<Ref> targets = resolve(name);
        if (targets.isEmpty()) {
            return Set.of(name);
        }
        Map<Ref, List<Ref>> parents = new HashMap<>();
        objects.forEach((owner, data) -> {
            for (Cell cell : data.properties.values()) {
                for (Ref child : cell.targets) {
                    parents.computeIfAbsent(child, ignored -> new ArrayList<>()).add(owner);
                }
            }
        });
        Set<Ref> affected = includeDescendants ? reachable(targets) : new HashSet<>(targets);
        ArrayDeque<Ref> pending = new ArrayDeque<>(affected);
        while (!pending.isEmpty()) {
            for (Ref parent : parents.getOrDefault(pending.removeFirst(), List.of())) {
                if (affected.add(parent)) {
                    pending.addLast(parent);
                }
            }
        }
        Set<String> observers = new HashSet<>();
        observers.add(name);
        points.forEach((alias, refs) -> {
            if (!java.util.Collections.disjoint(affected, refs)) {
                observers.add(alias);
            }
        });
        return observers;
    }

    public String runtimeType(String name) {
        Set<Ref> refs = resolve(name);
        if (refs.isEmpty()) {
            return null;
        }
        String type = refs.iterator().next().type;
        if (refs.size() == 1) {
            return type;
        }
        return type != null && refs.stream().allMatch(ref -> type.equals(ref.type)) ? type : null;
    }

    public Sequence sequence(String name) {
        Set<Ref> refs = resolve(name);
        if (refs.isEmpty()) {
            return null;
        }
        Sequence value = contents(refs.iterator().next(), 0);
        if (refs.size() == 1) {
            return value;
        }
        return value != null
                        && refs.stream().allMatch(ref -> value.equals(contents(ref, 0)))
                ? value
                : null;
    }

    // Представление и источник имеют разную идентичность. Повторное присваивание исходной
    // переменной не должно переносить представление на другую коллекцию.
    public void bindView(String name, String backing, int length) {
        Set<Ref> targets = resolve(backing);
        allocate(name, null, -1, null);
        if (!targets.isEmpty()) {
            Cell source = new Cell(FlowValue.number(length, length), null, targets);
            put(resolve(name), VIEW_SOURCE, source, false);
        }
    }

    private Sequence contents(Ref ref, int depth) {
        Data data = objects.get(ref);
        if (data == null || depth >= VIEW_DEPTH_LIMIT) {
            return null;
        }
        if (data.sequence != null) {
            return data.sequence;
        }
        Cell source = data.properties.get(VIEW_SOURCE);
        if (source == null || source.targets.size() != 1 || !source.value.isConstant()) {
            return null;
        }
        Ref backing = source.targets.iterator().next();
        long length = source.value.min();
        if (length < 0) {
            return contents(backing, depth + 1);
        }
        if (length > Sequence.LIMIT) {
            return null;
        }
        Data array = objects.getOrDefault(backing, Data.EMPTY);
        List<FlowValue> items = new ArrayList<>((int) length);
        for (int i = 0; i < length; i++) {
            Cell element = array.properties.get("[" + i + "]");
            if (element == null) {
                return null;
            }
            items.add(element.value);
        }
        return new Sequence(Sequence.Kind.LIST, items);
    }

    /** set(index, value) у Arrays.asList(array) меняет сам массив. */
    public boolean writeThroughView(String name, int index, FlowValue value) {
        Cell source = read(name, VIEW_SOURCE);
        if (source == null || source.targets.isEmpty() || !source.value.isConstant()
                || index < 0 || index >= source.value.min()) {
            return false;
        }
        put(source.targets, "[" + index + "]", new Cell(value, null, Set.of()), true);
        return true;
    }

    public Cell read(String name, String property) {
        Cell result = null;
        for (Ref ref : resolve(name)) {
            Cell value = objects.getOrDefault(ref, Data.EMPTY).properties.get(property);
            if (value == null) {
                return null;
            }
            result = result == null ? value : result.merge(value);
        }
        return result;
    }

    public FlowValue property(String name, String property) {
        Cell cell = read(name, property);
        return cell == null ? null : cell.value;
    }

    // Термы хранятся в версиях параметров при входе.
    public SmtFormula.Term expression(String owner, String property, SsaValues versions) {
        Cell cell = read(owner, property);
        if (cell == null || cell.term == null) {
            return null;
        }
        HashSet<SmtFormula.Input> inputs = new HashSet<SmtFormula.Input>();
        SymbolicSummary.collect(cell.term, inputs, 32);
        for (SmtFormula.Input input : inputs) {
            if (!input.equals(versions.get(input.name()))) {
                return null;
            }
        }
        return cell.term;
    }

    public void write(String name, String property, FlowValue value) {
        store(name, property, value, null, null, null);
    }

    public void store(String name, String property, FlowValue value, SmtFormula.Term term, String alias, String type) {
        Set<Ref> targets = alias != null ? ensure(alias) : type == null ? Set.of() : Set.of(new Ref(type, -1));
        put(ensure(name), property, new Cell(value, term, targets), true);
    }

    public Cell element(FlowValue value, SmtFormula.Term term, String alias) {
        return new Cell(value, term, alias == null ? Set.of() : ensure(alias));
    }

    /** Применяет снимок диапазона за одно копирование таблицы, включая пересекающиеся участки массива. */
    public void writeArray(String name, int start, List<Cell> elements, boolean mutation) {
        if (elements.isEmpty()) {
            return;
        }
        Set<Ref> refs = ensure(name);
        if (mutation) {
            for (Ref sibling : possibleArrays(refs)) {
                Data data = objects.get(sibling);
                Map<String, Cell> fields = new HashMap<>(data.properties);
                for (int i = 0; i < elements.size(); i++) {
                    weaken(fields, "[" + (start + i) + "]", elements.get(i));
                }
                objects.put(sibling, new Data(Map.copyOf(fields), null));
            }
        }
        for (Ref ref : refs) {
            if (mutation) {
                markChanged(ref);
            }
            Data previous = objects.getOrDefault(ref, Data.EMPTY);
            Map<String, Cell> fields = new HashMap<>(previous.properties);
            for (int i = 0; i < elements.size(); i++) {
                Cell cell = elements.get(i);
                linked |= !cell.targets.isEmpty();
                String key = "[" + (start + i) + "]";
                Cell old = fields.remove(key);
                if (fields.size() < MAX_PROPERTIES) {
                    if (refs.size() == 1) {
                        fields.put(key, cell);
                    } else if (old != null) {
                        fields.put(key, old.merge(cell));
                    }
                }
            }
            objects.put(ref, new Data(Map.copyOf(fields), previous.sequence));
        }
    }

    /** Запись через другой параметр может изменить уже известный элемент, но не гарантирует его значение. */
    public Set<Ref> possibleArrays(Set<Ref> targets) {
        if (parameters.size() < 2 || objects.isEmpty()) {
            return Set.of();
        }
        Set<Ref> result = null;
        for (Ref target : targets) {
            if (target.parameter < 0 || target.type == null || !target.type.endsWith("[]")) {
                continue;
            }
            for (Ref candidate : parameters.values()) {
                if (targets.contains(candidate) || !objects.containsKey(candidate)
                        || !arrayCompatible(target.type, candidate.type) || constraints.distinct(target, candidate)) {
                    continue;
                }
                if (result == null) {
                    result = new HashSet<>();
                }
                result.add(candidate);
            }
        }
        return result == null ? Set.of() : result;
    }

    public static boolean arrayCompatible(String left, String right) {
        if (right == null || !right.endsWith("[]")) {
            return false;
        }
        return left.equals(right) || !primitiveArray(left) && !primitiveArray(right);
    }

    public static boolean primitiveArray(String type) {
        return switch (type) {
            case "boolean[]", "byte[]", "char[]", "short[]", "int[]", "long[]", "float[]", "double[]" -> true;
            default -> false;
        };
    }

    public void weaken(Map<String, Cell> fields, String property, Cell value) {
        Cell previous = fields.get(property);
        if (previous != null) {
            fields.put(property, previous.merge(value));
        }
    }

    private void put(Set<Ref> refs, String property, Cell value, boolean mutation) {
        linked |= !value.targets.isEmpty();
        if (mutation && property.startsWith("[")) {
            for (Ref sibling : possibleArrays(refs)) {
                Data previous = objects.get(sibling);
                if (previous.properties.containsKey(property)) {
                    Map<String, Cell> fields = new HashMap<>(previous.properties);
                    weaken(fields, property, value);
                    objects.put(sibling, new Data(Map.copyOf(fields), null));
                }
            }
        }
        for (Ref ref : refs) {
            if (mutation) {
                markChanged(ref);
            }
            Data previous = objects.getOrDefault(ref, Data.EMPTY);
            Map<String, Cell> fields = new HashMap<>(previous.properties);
            Cell old = fields.remove(property);
            if (fields.size() < MAX_PROPERTIES) {
                if (refs.size() == 1) {
                    fields.put(property, value);
                } else if (old != null) {
                    fields.put(property, old.merge(value));
                }
            }
            objects.put(ref, new Data(Map.copyOf(fields), previous.sequence));
        }
    }

    // Снимок для кэша вызовов не содержит Ref и узлов AST. Каноническое имя первой
    // ссылки восстанавливает общие объекты и циклы при входе в вызываемый метод.
    public record Slot(String owner, String property, FlowValue value, SmtFormula.Term term, String target) {}

    public record Slice(Map<String, String> aliases, List<Slot> slots, Map<String, Sequence> sequences,
                        Set<ReferenceConstraints.Distinct> distinct) {
        public boolean empty() {
            return aliases.isEmpty() && slots.isEmpty() && sequences.isEmpty() && distinct.isEmpty();
        }
    }

    public Slice capture(
            Map<String, String> names, SsaValues versions, Map<SmtFormula.Term, SmtFormula.Term> bindings) {
        Map<Ref, String> paths = new HashMap<>();
        Map<String, String> aliases = new HashMap<>();
        ArrayList<HeapState.Slot> slots = new ArrayList<Slot>();
        HashMap<String, Sequence> sequences = new HashMap<String, Sequence>();
        record Visit(Ref ref, String formal, String actual, int depth) {}
        ArrayDeque<Visit> queue = new java.util.ArrayDeque<Visit>();
        names.forEach((formal, actual) -> {
            Set<Ref> refs = resolve(actual);
            if (refs.size() != 1) {
                return;
            }
            Ref ref = refs.iterator().next();
            String old = paths.putIfAbsent(ref, formal);
            if (old == null) {
                queue.add(new Visit(ref, formal, actual, 0));
            } else {
                aliases.put(formal, old);
            }
        });
        Set<ReferenceConstraints.Distinct> distinct = constraints.export(paths);
        while (!queue.isEmpty() && slots.size() < MAX_PROPERTIES) {
            Visit visit = queue.removeFirst();
            Data data = objects.get(visit.ref);
            if (data == null) {
                continue;
            }
            if (data.sequence != null && sequences.size() < 12) {
                sequences.put(visit.formal, data.sequence);
            }
            for (Entry<String, HeapState.Cell> entry : data.properties.entrySet()) {
                Cell cell = entry.getValue();
                String key = entry.getKey();
                String target = null;
                if (visit.depth < 5 && cell.targets.size() == 1) {
                    Ref child = cell.targets.iterator().next();
                    target = paths.get(child);
                    if (target == null) {
                        target = visit.formal + "." + key;
                        paths.put(child, target);
                        queue.add(new Visit(child, target, visit.actual + "." + key, visit.depth + 1));
                    }
                }
                SmtFormula.Term term = cell.term == null
                        ? null
                        : SymbolicSummary.project(expression(visit.actual, key, versions), bindings);
                slots.add(new Slot(visit.formal, key, CallContext.plain(cell.value), term, target));
                if (slots.size() >= MAX_PROPERTIES) {
                    break;
                }
            }
        }
        return new Slice(Map.copyOf(aliases), List.copyOf(slots), Map.copyOf(sequences), distinct);
    }

    public void seed(Slice slice) {
        slice.aliases.forEach((name, original) -> assumeSame(original, name));
        slice.distinct.forEach(pair -> assumeDistinct(pair.left(), pair.right()));
        for (Slot slot : slice.slots) {
            Set<Ref> targets = slot.target == null ? Set.of() : ensure(slot.target);
            put(ensure(slot.owner), slot.property, new Cell(slot.value, slot.term, targets), false);
        }
        slice.sequences.forEach((name, seq) -> resolve(name)
                .forEach(ref -> objects.put(ref, new Data(objects.getOrDefault(ref, Data.EMPTY).properties, seq))));
    }

    // Запись по пути p.child.value меняет и объект, достижимый из параметра p.
    private void markChanged(Ref ref) {
        if (ref.parameter >= 0) {
            changed.add(ref.parameter);
        }
        if (!linked) {
            return;
        }
        parameters.forEach((index, parameter) -> {
            if (!changed.contains(index) && reachable(Set.of(parameter)).contains(ref)) {
                changed.add(index);
            }
        });
    }

    public Map<String, FlowValue> snapshot(String name) {
        Set<Ref> refs = resolve(name);
        if (refs.size() != 1) {
            return Map.of();
        }
        Data data = objects.get(refs.iterator().next());
        if (data == null || data.properties.isEmpty()) {
            return Map.of();
        }
        Map<String, FlowValue> facts = new HashMap<>();
        data.properties.forEach((key, cell) -> {
            FlowValue value = cell.value;
            if (value.numeric() || value.isNull() || value.isNotNull()) {
                facts.put(key, CallContext.plain(value));
            }
        });
        return Map.copyOf(facts);
    }

    public void seed(String name, String property, FlowValue value) {
        put(ensure(name), property, new Cell(value, null, Set.of()), false);
    }

    public void replaceSequence(String name, Sequence sequence) {
        Set<Ref> refs = resolve(name);
        for (Ref ref : refs) {
            markChanged(ref);
            Sequence previous = objects.getOrDefault(ref, Data.EMPTY).sequence;
            boolean known = refs.size() == 1 || Objects.equals(previous, sequence);
            objects.put(ref, new Data(Map.of(), known ? sequence : null));
        }
    }

    public void invalidate(String name) {
        invalidate(name, Set.of());
    }

    public void invalidate(String name, Set<String> pendingWrites) {
        Set<Ref> refs = resolve(name);
        if (refs.isEmpty()) {
            return;
        }
        for (Ref ref : refs) {
            markChanged(ref);
        }
        for (Ref sibling : possibleArrays(refs)) {
            objects.remove(sibling);
        }
        for (Ref ref : reachable(refs)) {
            if (ref.parameter >= 0) {
                changed.add(ref.parameter);
            }
            Data previous = objects.remove(ref);
            if (previous != null && refs.size() > 1 && refs.contains(ref) && !pendingWrites.isEmpty()) {
                // Сводка меняет одну из возможных целей. Для остальных сохраняем
                // старые значения до слабого объединения в put(). Прочие факты забываем.
                Map<String, Cell> retained = new HashMap<>(previous.properties);
                retained.keySet().retainAll(pendingWrites);
                if (!retained.isEmpty()) {
                    objects.put(ref, new Data(Map.copyOf(retained), null));
                }
            }
        }
    }

    private Set<Ref> reachable(Set<Ref> roots) {
        Set<Ref> seen = new HashSet<>(roots);
        ArrayDeque<HeapState.Ref> work = new java.util.ArrayDeque<>(roots);
        while (!work.isEmpty()) {
            Data data = objects.get(work.removeFirst());
            if (data != null) {
                for (Cell cell : data.properties.values()) {
                    for (Ref child : cell.targets) {
                        if (seen.add(child)) {
                            work.add(child);
                        }
                    }
                }
            }
        }
        return seen;
    }

    public void join(HeapState a, HeapState b) {
        resources = a.resources.join(b.resources);
        constraints = a.constraints.intersect(b.constraints);
        escaped.addAll(a.escaped);
        escaped.addAll(b.escaped);
        linked = a.linked || b.linked;
        parameters.putAll(a.parameters);
        changed.addAll(a.changed);
        changed.addAll(b.changed);
        if (a.points.equals(b.points) && a.objects.equals(b.objects)) {
            points.putAll(a.points);
            objects.putAll(a.objects);
            return;
        }
        Set<String> names = new HashSet<>(a.points.keySet());
        names.addAll(b.points.keySet());
        for (String name : names) {
            Set<Ref> left = a.points.get(name);
            Set<Ref> right = b.points.get(name);
            if (left != null && left.equals(right)) {
                points.put(name, left);
            } else {
                Set<Ref> union = new HashSet<>();
                if (left != null) {
                    union.addAll(left);
                }
                if (right != null) {
                    union.addAll(right);
                }
                if (left == null || right == null) {
                    union.add(new Ref(null, -1));
                }
                if (union.size() > MAX_TARGETS) {
                    // Без множества целей нельзя считать состояние возможных псевдонимов неизменным.
                    points.clear();
                    objects.clear();
                    changed.addAll(parameters.keySet());
                    return;
                }
                points.put(name, Set.copyOf(union));
            }
        }
        Set<Ref> live = new HashSet<>(parameters.values());
        points.values().forEach(live::addAll);
        live.addAll(a.reachable(live));
        live.addAll(b.reachable(live));
        for (Ref ref : live) {
            Data left = a.objects.getOrDefault(ref, Data.EMPTY);
            Data right = b.objects.getOrDefault(ref, Data.EMPTY);
            if (left != Data.EMPTY || right != Data.EMPTY) {
                objects.put(ref, left.merge(right));
            }
        }
    }

    // В цикле один и тот же new создаёт новый объект на каждой итерации.
    // Не продолжаем накапливать идентификаторы, если ссылка уже менялась.
    public void widen(HeapState before) {
        for (String name : Set.copyOf(points.keySet())) {
            if (!points.get(name).equals(before.points.get(name))) {
                invalidate(name);
                detach(name);
            }
        }
    }

    public boolean sameAs(HeapState other) {
        return constraints.equals(other.constraints) && resources.equals(other.resources) && points.equals(other.points)
                && objects.equals(other.objects) && changed.equals(other.changed);
    }

    public Map<Integer, Map<String, FlowValue>> effects() {
        Map<Integer, Map<String, FlowValue>> result = new HashMap<>();
        for (int index : changed) {
            Data data = objects.getOrDefault(parameters.get(index), Data.EMPTY);
            Map<String, FlowValue> writes = new HashMap<>();
            // Сохраняем номер формального аргумента, чтобы подставить значение из места вызова.
            data.properties.forEach((key, value) -> writes.put(key, value.value.withReason("", null)));
            if (data.sequence != null && (data.sequence.collection() || data.sequence.kind() == Sequence.Kind.MAP)) {
                int count = data.sequence.values().size();
                writes.put(".size()", FlowValue.number(count, count));
            }
            result.put(index, Map.copyOf(writes));
        }
        return Map.copyOf(result);
    }
}
