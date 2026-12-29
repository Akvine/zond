package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryMethodArguments;
import ru.akvine.zond.rules.support.QueryParameters;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.RepositoryBindings;
import ru.akvine.zond.rules.support.RepositoryPagination;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class QueryParameterMismatchRule extends AbstractRule {
    private static final String PARAM = "Param";
    private static final Pattern DOCUMENT_QUERY = Pattern.compile("^\\s*[{\\[]");
    private static final Pattern CYPHER_QUERY =
            Pattern.compile("(?i)\\b(match|merge|create)\\s*\\(|^\\s*(unwind|call)\\b");
    private static final Pattern IN_PREFIX = Pattern.compile("(?i)\\bin\\s*$");
    private static final Pattern EQUALS_PREFIX = Pattern.compile("(?:=|<>|!=)\\s*$");
    private static final Set<String> COLLECTION_TYPES = Set.of(
            "Collection", "List", "Set", "Iterable", "ArrayList", "HashSet", "LinkedList", "SortedSet", "TreeSet");

    @Override
    public String code() {
        return RuleCodes.QUERY_PARAMETER_MISMATCH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сверяет имена, номера и типы параметров @Query, @NativeQuery и countQuery с сигнатурой метода";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            Optional<AnnotationExpr> query = Queries.find(method);
            if (query.isEmpty()) {
                continue;
            }
            for (String problem : findProblems(query.get(), method)) {
                violations.add(violation(sourceFile, method,
                        "Запрос метода '" + method.getNameAsString() + "' — " + problem));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public record Signature(List<Parameter> bindable, Map<String, Integer> byName, boolean namesKnown,
                            boolean nativeSql, boolean jpa, QueryMethodArguments arguments) {
    }

    public Set<String> findProblems(AnnotationExpr query, MethodDeclaration method) {
        Set<String> problems = new LinkedHashSet<>();
        List<Parameter> bindable = method.getParameters().stream()
                .filter(parameter -> !isSpecial(parameter, method)).toList();
        Optional<String> value = Queries.text(query);
        Optional<String> count = Queries.countQuery(query);
        if (value.isEmpty() && count.isEmpty()) {
            return problems;
        }
        // В JSON и Cypher свои правила связывания. Здесь проверяем только выход номера за границы.
        if (value.filter(text -> DOCUMENT_QUERY.matcher(text).find() || CYPHER_QUERY.matcher(text).find()).isPresent()) {
            RepositoryBindings.documentProblems(value.get(), bindable.size(), problems);
            return problems;
        }

        Signature signature = signature(method, bindable, Queries.isNative(query), problems);
        Set<Integer> used = new LinkedHashSet<>();
        boolean invalidPosition = value.isPresent() && checkBindings(value.get(), signature, used, problems);
        if (count.isPresent()) {
            Set<String> countProblems = new LinkedHashSet<>();
            invalidPosition |= checkBindings(count.get(), signature, used, countProblems);
            for (String problem : countProblems) {
                if (!problems.contains(problem)) {
                    problems.add("countQuery — " + problem);
                }
            }
        }
        // Запрос подсчёта может не использовать параметры сортировки или проекции основного запроса.
        // Один неверный индекс при единственном оставшемся аргументе уже объясняет отсутствие привязки.
        boolean explained = invalidPosition && used.size() + 1 == bindable.size();
        if (!explained && value.isPresent() && (count.isPresent() || Queries.member(query, "countQuery").isEmpty())) {
            signature.byName().forEach((name, index) -> {
                if (Annotations.has(bindable.get(index), PARAM) && !used.contains(index)) {
                    problems.add("параметр @Param(\"" + name + "\") в запросе не используется — условие по нему"
                            + " забыли либо в имени опечатка");
                }
            });
        }
        return problems;
    }

    public Signature signature(MethodDeclaration method, List<Parameter> bindable, boolean nativeSql, Set<String> problems) {
        Map<String, Integer> byName = new LinkedHashMap<>();
        boolean namesKnown = true;
        for (int index = 0; index < bindable.size(); index++) {
            Optional<String> name = nameInQuery(bindable.get(index));
            if (name.isEmpty()) {
                namesKnown = false;
            } else if (byName.putIfAbsent(name.get(), index) != null) {
                problems.add("несколько параметров метода связаны с одним именем ':" + name.get() + "'");
            }
        }
        return new Signature(bindable, byName, namesKnown, nativeSql, nativeSql || RepositoryBindings.isJpa(method),
                QueryMethodArguments.of(method, bindable));
    }

    private String missingName(String token, Signature signature, Set<Integer> used) {
        String javaName = token.substring(1);
        for (Map.Entry<String, Integer> entry : signature.byName().entrySet()) {
            Parameter candidate = signature.bindable().get(entry.getValue());
            if (candidate.getNameAsString().equals(javaName) && Annotations.has(candidate, PARAM)) {
                // Указываем обе стороны несовпадения в одном сообщении.
                used.add(entry.getValue());
                return "для '" + token + "' нет привязки. Java-параметр '" + javaName
                        + "' связан через @Param(\"" + entry.getKey() + "\"). Согласуйте имена в аннотации и запросе";
            }
        }
        return "параметра '" + token + "' нет среди параметров метода. Проверьте имя и @Param";
    }

    /** Возвращает признак неверного номера, чтобы не дублировать предупреждение о пропущенной привязке. */
    public boolean checkBindings(String text, Signature signature, Set<Integer> used, Set<String> problems) {
        boolean invalidPosition = false;
        RepositoryBindings bindings = RepositoryBindings.parse(text);
        if (signature.jpa() && !signature.nativeSql() && bindings.mixesNamedAndPositional()) {
            problems.add("в одном JPQL смешаны именованные и позиционные параметры. Выберите один способ привязки");
        }
        // Cassandra, MongoDB и некоторые другие хранилища нумеруют параметры с нуля.
        int first = !signature.jpa() && bindings.containsZero() ? 0 : 1;
        for (QueryParameters.Token token : bindings.tokens()) {
            int index;
            String value = token.value();
            if (value.startsWith(":")) {
                index = signature.byName().getOrDefault(value.substring(1), -1);
                if (index < 0) {
                    if (signature.namesKnown()) {
                        problems.add(missingName(value, signature, used));
                    }
                    continue;
                }
            } else if (!value.equals("?")) {
                index = RepositoryBindings.index(value, first);
                if (index < 0 || index >= signature.bindable().size()) {
                    invalidPosition = true;
                    problems.add(RepositoryBindings.invalidNumber(value, signature.bindable().size()));
                    continue;
                }
            } else {
                // В нативном SQL знак вопроса может быть оператором PostgreSQL.
                used.addAll(signature.byName().values());
                continue;
            }
            used.add(index);
            describeCollectionMisuse(bindings.masked(), token, signature.bindable().get(index), signature.nativeSql())
                    .ifPresent(problems::add);
        }
        return signature.arguments().checkBindings(bindings.expressions(), signature.byName(),
                signature.namesKnown(), used, problems) || invalidPosition;
    }

    public Optional<String> describeCollectionMisuse(String query, QueryParameters.Token token,
                                                      Parameter parameter, boolean nativeSql) {
        String type = LocalTypes.typeName(parameter.getType());
        boolean array = parameter.getType().isArrayType() || parameter.isVarArgs();
        boolean collection = COLLECTION_TYPES.contains(type) || array;
        String reference = token.value();
        // IN (:id, :other) допускает отдельные скаляры, а IN :ids требует набор.
        if (!collection && IN_PREFIX.matcher(query).region(0, token.offset()).find()) {
            return Optional.of("параметр '" + reference + "' стоит в IN, а объявлен как " + type
                    + ". Для IN без скобок нужен набор значений");
        }
        // byte[] и массивы SQL сравниваются как единое значение.
        if (collection && !array && !nativeSql && EQUALS_PREFIX.matcher(query).region(0, token.offset()).find()) {
            return Optional.of("параметр '" + reference + "' — коллекция, а сравнивается через '='. Используйте IN");
        }
        return Optional.empty();
    }

    public boolean isSpecial(Parameter parameter, MethodDeclaration method) {
        String type = LocalTypes.typeName(parameter.getType());
        if (!RepositoryPagination.special(parameter.getType()).isEmpty()) {
            return true;
        }
        if (!type.equals("Class") || Annotations.has(parameter, PARAM)) {
            return false;
        }
        // <T> List<T> findByName(String name, Class<T> projection)
        return method.getTypeParameters().stream().anyMatch(variable ->
                parameter.getType().asString().equals("Class<" + variable.getNameAsString() + ">")
                        && method.getType().findAll(ClassOrInterfaceType.class).stream()
                        .anyMatch(result -> result.getNameAsString().equals(variable.getNameAsString())));
    }

    public Optional<String> nameInQuery(Parameter parameter) {
        Optional<AnnotationExpr> param = Annotations.find(parameter, PARAM);
        if (param.isEmpty()) {
            return Optional.of(parameter.getNameAsString());
        }
        AnnotationExpr annotation = param.get();
        Optional<Expression> value = annotation.isSingleMemberAnnotationExpr()
                ? Optional.of(annotation.asSingleMemberAnnotationExpr().getMemberValue())
                : Queries.member(annotation, "value");
        return value.flatMap(QueryTexts::constant);
    }
}
