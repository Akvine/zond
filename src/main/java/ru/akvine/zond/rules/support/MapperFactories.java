package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Возвращает тип создаваемого объекта в точке его создания, без текста аргументов. */
public final class MapperFactories {
    private static final String JACKSON = "com.fasterxml.jackson.";
    private static final String JACKSON_3 = "tools.jackson.";
    private static final String GSON_BUILDER = "com.google.gson.GsonBuilder";
    private static final Map<String, List<String>> MAPPERS = Map.of(
            "ObjectMapper", List.of(JACKSON + "databind.ObjectMapper", JACKSON_3 + "databind.ObjectMapper",
                    "org.codehaus.jackson.map.ObjectMapper", "org.testcontainers.shaded." + JACKSON + "databind.ObjectMapper"),
            "JsonMapper", List.of(JACKSON + "databind.json.JsonMapper", JACKSON_3 + "databind.json.JsonMapper"),
            "XmlMapper", List.of(JACKSON + "dataformat.xml.XmlMapper", JACKSON_3 + "dataformat.xml.XmlMapper"),
            "Gson", List.of("com.google.gson.Gson"));
    private static final Map<String, List<String>> XML = Map.of(
            "JAXBContext", List.of("javax.xml.bind.JAXBContext", "jakarta.xml.bind.JAXBContext"),
            "DocumentBuilderFactory", List.of("javax.xml.parsers.DocumentBuilderFactory"),
            "TransformerFactory", List.of("javax.xml.transform.TransformerFactory"),
            "XPathFactory", List.of("javax.xml.xpath.XPathFactory"),
            "SAXParserFactory", List.of("javax.xml.parsers.SAXParserFactory"),
            "XMLInputFactory", List.of("javax.xml.stream.XMLInputFactory"),
            "XMLOutputFactory", List.of("javax.xml.stream.XMLOutputFactory"),
            "XMLEventFactory", List.of("javax.xml.stream.XMLEventFactory"),
            "SchemaFactory", List.of("javax.xml.validation.SchemaFactory"),
            "DatatypeFactory", List.of("javax.xml.datatype.DatatypeFactory"));
    private static final Set<String> XML_METHODS = Set.of("newInstance", "newFactory", "newDefaultInstance",
            "newDefaultFactory", "newNSInstance", "newDefaultNSInstance");
    private static final int MAX_LINKS = 12;

    private MapperFactories() {
    }

    /** build() в Jackson 2 отдаёт уже созданный объект. Он тоже заполняет ячейку computeIfAbsent. */
    public static boolean nonNull(MethodCallExpr call) {
        if (created(call) != null) {
            return true;
        }
        if (!call.getNameAsString().equals("build")) {
            return false;
        }
        Expression current = call.getScope().orElse(null);
        for (int step = 0; current != null && step < MAX_LINKS; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr link)) {
                return false;
            }
            if (Evidence.named(link, "builder", "rebuild")) {
                return created(link) != null;
            }
            current = link.getScope().orElse(null);
        }
        return false;
    }

    public static boolean supported(String type) {
        return MAPPERS.containsKey(type) || XML.containsKey(type);
    }

    public static String created(Expression site) {
        if (site instanceof ObjectCreationExpr creation) {
            return mapper(creation.getType());
        }
        if (site instanceof MethodCallExpr call) {
            String name = call.getNameAsString();
            if (XML_METHODS.contains(name)) {
                return staticOwner(call, XML);
            }
            return product(call.getScope().orElse(null), name, call);
        }
        if (site instanceof MethodReferenceExpr reference) {
            String name = reference.getIdentifier();
            Expression receiver = reference.getScope();
            if (name.equals("new") && receiver.isTypeExpr()) {
                return mapper(receiver.asTypeExpr().getType());
            }
            if (XML_METHODS.contains(name) && receiver.isTypeExpr()
                    && MethodReferences.receiverName(reference).isEmpty()) {
                return compatible(receiver.asTypeExpr().getType(), XML);
            }
            return product(receiver, name, reference);
        }
        return null;
    }

    public static String product(Expression receiver, String name, Expression site) {
        // В Jackson 2 builder() уже создаёт маппер, а build() возвращает тот же экземпляр.
        // В Jackson 3 builder хранит настройки, и экземпляр появляется лишь при build().
        return switch (name) {
            case "builder" -> builderFactory(site, false);
            case "rebuild" -> existingMapper(receiver, site, false);
            case "copy", "copyWith" -> existingMapper(receiver, site, false);
            case "build" -> built(receiver, site, false);
            case "create" -> built(receiver, site, true);
            default -> null;
        };
    }

    public static String mapper(Type type) {
        return compatible(type, MAPPERS);
    }

    public static String compatible(Type type, Map<String, List<String>> candidates) {
        if (type == null || !type.isClassOrInterfaceType()) {
            return null;
        }
        String simple = type.asClassOrInterfaceType().getNameAsString();
        List<String> owners = candidates.get(simple);
        return owners != null && owners.stream().anyMatch(owner -> LibraryTypes.compatible(type, owner)) ? simple : null;
    }

    public static String staticOwner(MethodCallExpr call, Map<String, List<String>> candidates) {
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null) {
            for (Map.Entry<String, List<String>> candidate : candidates.entrySet()) {
                if (candidate.getValue().stream().anyMatch(owner -> LibrarySymbols.on(call, owner))) {
                    return candidate.getKey();
                }
            }
            return null;
        }
        String name = simpleName(receiver);
        List<String> owners = candidates.get(name);
        return owners != null && owners.stream().anyMatch(owner -> LibrarySymbols.on(call, owner)) ? name : null;
    }

    public static String simpleName(Expression receiver) {
        if (receiver.isNameExpr()) {
            return receiver.asNameExpr().getNameAsString();
        }
        if (receiver.isFieldAccessExpr()) {
            return receiver.asFieldAccessExpr().getNameAsString();
        }
        if (receiver.isTypeExpr() && receiver.asTypeExpr().getType().isClassOrInterfaceType()) {
            return receiver.asTypeExpr().getType().asClassOrInterfaceType().getNameAsString();
        }
        return "";
    }

    public static String builderFactory(Expression expression, boolean versionThree) {
        String type;
        if (expression instanceof MethodCallExpr call) {
            type = staticOwner(call, MAPPERS);
        } else if (expression instanceof MethodReferenceExpr reference && reference.getScope().isTypeExpr()
                && MethodReferences.receiverName(reference).isEmpty()) {
            type = mapper(reference.getScope().asTypeExpr().getType());
        } else {
            return null;
        }
        if (!"JsonMapper".equals(type) && !"XmlMapper".equals(type)) {
            return null;
        }
        String qualified = MAPPERS.get(type).get(1);
        boolean third = expression instanceof MethodCallExpr call && call.getScope().isEmpty()
                ? LibrarySymbols.on(call, qualified) : jackson3(expression, type, qualified);
        return third == versionThree ? type : null;
    }

    public static boolean jackson3(Expression expression, String name, String qualified) {
        Expression receiver = expression instanceof MethodCallExpr call ? call.getScope().orElse(null)
                : expression instanceof MethodReferenceExpr reference ? reference.getScope() : null;
        if (receiver != null && (receiver.isFieldAccessExpr() || receiver.isTypeExpr())) {
            String written = Nodes.text(receiver);
            if (written.contains(".")) {
                return written.equals(qualified);
            }
        }
        return LibraryTypes.imported(expression, qualified, name);
    }

    public static String existingMapper(Expression receiver, Expression site, boolean versionThree) {
        if (receiver == null) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(receiver);
        if (current instanceof MethodCallExpr factory && factory.getNameAsString().equals("shared")) {
            return versionThree ? staticOwner(factory, MAPPERS) : null;
        }
        Type type = current.isObjectCreationExpr() ? current.asObjectCreationExpr().getType() : declared(receiver, site);
        String mapper = mapper(type);
        if (mapper == null || mapper.equals("Gson")) {
            return null;
        }
        String written = type.asClassOrInterfaceType().getNameWithScope();
        boolean third = written.contains(".") ? written.startsWith(JACKSON_3)
                : LibraryTypes.imported(type, MAPPERS.get(mapper).get(1), mapper);
        return third == versionThree ? mapper : null;
    }

    public static Type declared(Expression value, Expression site) {
        if (value.isTypeExpr() && site instanceof MethodReferenceExpr reference) {
            String variable = MethodReferences.receiverName(reference);
            return LocalTypes.findDeclaration(reference, variable).flatMap(LibraryTypes::declarationType)
                    .orElse(value.asTypeExpr().getType());
        }
        return LibraryTypes.declared(value).orElse(null);
    }

    public static String built(Expression receiver, Expression site, boolean gson) {
        Expression current = receiver;
        for (int step = 0; current != null && step < MAX_LINKS; step++) {
            current = LocalTypes.initialExpression(current);
            if (current instanceof ObjectCreationExpr creation) {
                return gson && LibraryTypes.compatible(creation.getType(), GSON_BUILDER) ? "Gson" : null;
            }
            if (!(current instanceof MethodCallExpr call)) {
                return builderType(declared(current, site), gson);
            }
            if (Evidence.named(call, "builder", "builderWithJackson2Defaults")) {
                return gson ? null : builderFactory(call, true);
            }
            if (call.getNameAsString().equals("rebuild")) {
                return gson ? null : existingMapper(call.getScope().orElse(null), call, true);
            }
            if (call.getScope().isEmpty() || call.getScope().get().isThisExpr()) {
                return builderType(localReturnType(call), gson);
            }
            current = call.getScope().get();
        }
        return null;
    }

    public static Type localReturnType(MethodCallExpr call) {
        Node owner = Nodes.enclosingCallable(call).flatMap(Node::getParentNode).orElse(null);
        if (owner instanceof TypeDeclaration<?> declaration) {
            return MethodCalls.findCallee(call, declaration).map(MethodDeclaration::getType).orElse(null);
        }
        return null;
    }

    public static String builderType(Type type, boolean gson) {
        if (type == null || !type.isClassOrInterfaceType()) {
            return null;
        }
        if (gson) {
            return LibraryTypes.compatible(type, GSON_BUILDER) ? "Gson" : null;
        }
        if (!type.asClassOrInterfaceType().getNameAsString().equals("Builder")) {
            return null;
        }
        Type owner = type.asClassOrInterfaceType().getScope().orElse(null);
        String mapper = mapper(owner);
        if (!"JsonMapper".equals(mapper) && !"XmlMapper".equals(mapper)) {
            return null;
        }
        String written = owner.asClassOrInterfaceType().getNameWithScope();
        return (written.contains(".") ? written.startsWith(JACKSON_3)
                : LibraryTypes.imported(type, MAPPERS.get(mapper).get(1), mapper)) ? mapper : null;
    }
}
