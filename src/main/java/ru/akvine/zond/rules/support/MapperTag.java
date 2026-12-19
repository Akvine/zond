package ru.akvine.zond.rules.support;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Сохраняет порядок текста, CDATA и вложенных тегов маппера, не обращаясь к внешним ресурсам. */
public record MapperTag(String name, int line, Map<String, String> attributes, List<MapperTag> children, String text) {
    public static final int MAX_DEPTH = 48;

    public String attribute(String name) {
        return attributes.getOrDefault(name, "");
    }

    public static MapperTag start(XMLStreamReader reader) {
        Map<String, String> attributes = new HashMap<>();
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            attributes.put(reader.getAttributeLocalName(i), reader.getAttributeValue(i));
        }
        return new MapperTag(reader.getLocalName(), reader.getLocation().getLineNumber(), attributes, new ArrayList<>(), "");
    }

    public static MapperTag parse(String xml) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);
        factory.setXMLResolver((publicId, systemId, base, namespace) -> {
            throw new XMLStreamException("Загрузка внешних документов отключена");
        });
        XMLStreamReader reader = factory.createXMLStreamReader(new StringReader(xml));
        Deque<MapperTag> stack = new ArrayDeque<>();
        MapperTag root = null;
        try {
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    if (stack.size() >= MAX_DEPTH) {
                        return null;
                    }
                    MapperTag tag = start(reader);
                    if (stack.isEmpty()) {
                        root = tag;
                    } else {
                        stack.peek().children().add(tag);
                    }
                    stack.push(tag);
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    stack.pop();
                } else if (event == XMLStreamConstants.CHARACTERS && !stack.isEmpty() && !reader.isWhiteSpace()) {
                    stack.peek().children().add(new MapperTag("#text", 0, Map.of(), List.of(), reader.getText()));
                } else if (event == XMLStreamConstants.ENTITY_REFERENCE) {
                    return null;
                }
            }
            return root;
        } finally {
            reader.close();
        }
    }
}
