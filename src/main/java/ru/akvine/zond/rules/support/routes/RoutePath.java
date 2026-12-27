package ru.akvine.zond.rules.support.routes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Выделяем ограничения переменных без выполнения произвольного регулярного выражения из проекта. */
public record RoutePath(String path, String shape, List<Variable> variables, String problem) {
    public record Variable(String name, String constraint, int segment, boolean tail) {
    }

    public static String join(String first, String second) {
        if (first.isEmpty()) {
            return second.isEmpty() || second.startsWith("/") ? second : "/" + second;
        }
        String base = first.startsWith("/") ? first : "/" + first;
        if (second.isEmpty()) {
            return base;
        }
        if (base.endsWith("/")) {
            return base + (second.startsWith("/") ? second.substring(1) : second);
        }
        return base + (second.startsWith("/") ? "" : "/") + second;
    }

    public static RoutePath parse(String path) {
        List<Variable> variables = new ArrayList<>();
        Set<String> names = new HashSet<>();
        StringBuilder shape = new StringBuilder();
        int segment = -1;
        int multiple = 0;
        String problem = "";
        for (int i = 0; i < path.length(); i++) {
            char current = path.charAt(i);
            if (current == '/') {
                segment++;
                if (path.startsWith("/**", i) && (i + 3 == path.length() || path.charAt(i + 3) == '/')) {
                    multiple++;
                    if (i > 0 && i + 3 != path.length()) {
                        problem = "Шаблон ** расположен между сегментами пути";
                    }
                }
            }
            if (current == '}' && (i == 0 || path.charAt(i - 1) != '\\')) {
                problem = "Лишняя закрывающая скобка в пути";
            }
            if (current != '{' || i > 0 && path.charAt(i - 1) == '\\') {
                shape.append(current);
                continue;
            }
            int end = closing(path, i);
            if (end < 0) {
                problem = "Не закрыта переменная пути";
                break;
            }
            String body = path.substring(i + 1, end);
            int separator = body.indexOf(':');
            String name = separator < 0 ? body : body.substring(0, separator);
            String constraint = separator < 0 ? "" : body.substring(separator + 1);
            boolean tail = name.startsWith("*");
            if (tail) {
                name = name.substring(1);
                multiple++;
            }
            if (!validName(name)) {
                problem = "Недопустимое имя переменной пути " + name;
            } else if (!names.add(name)) {
                problem = "Повторно объявлена переменная " + name;
            } else if (tail && !wholeSegment(path, i, end)) {
                problem = "Переменная остатка пути занимает только часть сегмента";
            } else if (tail && i > 1 && end != path.length() - 1) {
                problem = "Переменная остатка пути расположена между сегментами";
            } else if (separator >= 0 && constraint.isEmpty()) {
                problem = "Пустое ограничение у переменной " + name;
            }
            variables.add(new Variable(name, constraint, segment, tail));
            shape.append(tail ? "{*}" : "{}");
            i = end;
        }
        if (multiple > 1) {
            problem = "Несколько шаблонов захватывают остаток пути";
        }
        return new RoutePath(path, shape.toString(), List.copyOf(variables), problem);
    }

    private static boolean wholeSegment(String path, int begin, int end) {
        return (begin == 0 || path.charAt(begin - 1) == '/')
                && (end == path.length() - 1 || path.charAt(end + 1) == '/');
    }

    private static boolean validName(String name) {
        if (name.isEmpty()) {
            return true;
        }
        if (!Character.isJavaIdentifierStart(name.charAt(0))) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            if (!Character.isJavaIdentifierPart(name.charAt(i)) && name.charAt(i) != '-') {
                return false;
            }
        }
        return true;
    }

    private static int closing(String path, int start) {
        int depth = 1;
        for (int i = start + 1; i < path.length(); i++) {
            char current = path.charAt(i);
            if (current == '\\') {
                i++;
            } else if (current == '{') {
                depth++;
            } else if (current == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    public boolean contains(String name) {
        return variables.stream().anyMatch(variable -> variable.name().equals(name));
    }

    public boolean covers(RoutePath other) {
        if (!shape.equals(other.shape()) || variables.size() != other.variables().size()) {
            return false;
        }
        for (int index = 0; index < variables.size(); index++) {
            String condition = variables.get(index).constraint();
            if (!condition.isEmpty() && !condition.equals(other.variables().get(index).constraint())) {
                return false;
            }
        }
        return true;
    }

    public boolean overlaps(RoutePath other) {
        if (!shape.equals(other.shape()) || variables.size() != other.variables().size()) {
            return false;
        }
        for (int index = 0; index < variables.size(); index++) {
            String left = variables.get(index).constraint();
            String right = other.variables().get(index).constraint();
            if (!RouteConstraint.overlaps(left, right)) {
                return false;
            }
        }
        return true;
    }
}
