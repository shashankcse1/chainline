package com.chainline.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class XmlSupport {
    private XmlSupport() {}

    public static boolean looksLikeXml(String body) {
        if (body == null) {
            return false;
        }
        String trimmed = body.trim();
        return trimmed.startsWith("<") && trimmed.endsWith(">");
    }

    public static boolean hasFault(String raw, JsonNode parsed) {
        if (raw != null) {
            String compact = raw.replaceAll("\\s+", "");
            if (compact.matches("(?s).*</?([A-Za-z0-9_]+:)?Fault[\\s>/].*")
                    || compact.contains(":Fault>")
                    || compact.contains("<Fault>")
                    || compact.contains("<Fault/>")) {
                return true;
            }
        }
        return containsFault(parsed);
    }

    private static boolean containsFault(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return false;
        }
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String name = entry.getKey();
                if ("Fault".equals(name) || name.endsWith(":Fault")) {
                    return true;
                }
                if (containsFault(entry.getValue())) {
                    return true;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                if (containsFault(child)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static JsonNode parse(ObjectMapper mapper, String body) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            setFeature(factory, "http://xml.org/sax/features/external-general-entities", false);
            setFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
            factory.setExpandEntityReferences(false);
            factory.setXIncludeAware(false);
            Document document = factory.newDocumentBuilder()
                    .parse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            Element root = document.getDocumentElement();
            ObjectNode output = mapper.createObjectNode();
            output.set(root.getTagName(), toJson(mapper, root));
            return output;
        } catch (Exception ex) {
            return mapper.getNodeFactory().textNode(body);
        }
    }

    private static void setFeature(DocumentBuilderFactory factory, String feature, boolean enabled) {
        try {
            factory.setFeature(feature, enabled);
        } catch (Exception ignored) {
            // Keep parsing when the XML implementation does not expose this feature.
        }
    }

    private static JsonNode toJson(ObjectMapper mapper, Element element) {
        NodeList children = element.getChildNodes();
        ObjectNode object = mapper.createObjectNode();
        StringBuilder text = new StringBuilder();
        boolean hasElement = false;
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE) {
                hasElement = true;
                String name = child.getNodeName();
                JsonNode value = toJson(mapper, (Element) child);
                if (object.has(name)) {
                    JsonNode existing = object.get(name);
                    ArrayNode array = existing.isArray() ? (ArrayNode) existing : mapper.createArrayNode().add(existing);
                    array.add(value);
                    object.set(name, array);
                } else {
                    object.set(name, value);
                }
            } else if (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE) {
                text.append(child.getTextContent());
            }
        }
        if (!hasElement) {
            return mapper.getNodeFactory().textNode(text.toString().trim());
        }
        String leftover = text.toString().trim();
        if (!leftover.isBlank()) {
            object.put("value", leftover);
        }
        return object;
    }
}
