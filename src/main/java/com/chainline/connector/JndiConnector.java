package com.chainline.connector;

import com.chainline.config.ChainlineProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Hashtable;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.BasicAttribute;
import javax.naming.directory.BasicAttributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import javax.naming.directory.ModificationItem;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import org.springframework.stereotype.Component;

@Component
public class JndiConnector {
    private final ObjectMapper mapper;
    private final ChainlineProperties properties;

    public JndiConnector(ObjectMapper mapper, ChainlineProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    public StepResult execute(JsonNode connectionConfig, JsonNode step) {
        String operation = step.path("operation").asText("search").toLowerCase(Locale.ROOT);
        try {
            return switch (operation) {
                case "search" -> search(connectionConfig, step);
                case "lookup", "read" -> lookup(connectionConfig, step);
                case "authenticate", "bind" -> authenticate(connectionConfig, step);
                case "add", "create" -> add(connectionConfig, step);
                case "modify", "update" -> modify(connectionConfig, step);
                case "delete" -> delete(connectionConfig, step);
                case "compare" -> compare(connectionConfig, step);
                default -> StepResult.fail("Unsupported JNDI operation: " + operation, null);
            };
        } catch (Exception ex) {
            return StepResult.fail(message(ex), null);
        }
    }

    public StepResult test(JsonNode connectionConfig) {
        DirContext context = null;
        try {
            context = open(connectionConfig, connectionConfig);
            ObjectNode output = mapper.createObjectNode();
            output.put("ok", true);
            output.put("providerUrl", providerUrl(connectionConfig));
            String baseDn = connectionConfig.path("baseDn").asText("");
            if (!baseDn.isBlank()) {
                Attributes attributes = context.getAttributes(baseDn, new String[] {"objectClass"});
                output.put("baseDn", baseDn);
                output.put("baseDnReadable", attributes != null);
            }
            return StepResult.ok(output);
        } catch (Exception ex) {
            return StepResult.fail(message(ex), null);
        } finally {
            close(context);
        }
    }

    private StepResult search(JsonNode connectionConfig, JsonNode step) throws NamingException {
        String baseDn = firstNonBlank(step.path("baseDn").asText(null), connectionConfig.path("baseDn").asText(null));
        if (baseDn == null) {
            throw new IllegalArgumentException("search requires baseDn");
        }
        String filter = LdapFilters.fromConfig(step.get("filter"));
        SearchControls controls = new SearchControls();
        controls.setSearchScope(scope(step.path("scope").asText("subtree")));
        controls.setCountLimit(step.path("sizeLimit").asLong(connectionConfig.path("sizeLimit").asLong(100)));
        controls.setTimeLimit(step.path("timeoutMs").asInt(connectionConfig.path("timeoutMs").asInt(properties.getDefaultTimeoutMs())));
        String[] attributes = attributeNames(step.get("attributes"));
        if (attributes != null) {
            controls.setReturningAttributes(attributes);
        }

        ArrayNode entries = mapper.createArrayNode();
        DirContext context = null;
        try {
            context = open(connectionConfig, connectionConfig);
            NamingEnumeration<SearchResult> results = context.search(baseDn, filter, controls);
            while (results.hasMore()) {
                entries.add(entry(results.next()));
            }
            results.close();
        } finally {
            close(context);
        }
        ObjectNode output = mapper.createObjectNode();
        output.put("filter", filter);
        output.put("baseDn", baseDn);
        output.set("entries", entries);
        output.put("count", entries.size());
        if (!entries.isEmpty()) {
            output.set("first", entries.get(0));
        }
        return StepResult.ok(output);
    }

    private StepResult lookup(JsonNode connectionConfig, JsonNode step) throws NamingException {
        String dn = required(step, "dn");
        DirContext context = null;
        try {
            context = open(connectionConfig, connectionConfig);
            Attributes attributes = context.getAttributes(dn, attributeNames(step.get("attributes")));
            ObjectNode output = mapper.createObjectNode();
            output.put("dn", dn);
            output.set("attributes", attributes(attributes));
            return StepResult.ok(output);
        } finally {
            close(context);
        }
    }

    private StepResult authenticate(JsonNode connectionConfig, JsonNode step) {
        String principal = firstNonBlank(step.path("principal").asText(null), step.path("dn").asText(null), step.path("username").asText(null));
        String credentials = step.path("credentials").asText(step.path("password").asText(null));
        if (principal == null || credentials == null) {
            throw new IllegalArgumentException("authenticate requires principal and credentials");
        }
        ObjectNode bindConfig = connectionConfig.deepCopy();
        bindConfig.put("bindDn", principal);
        bindConfig.put("username", principal);
        bindConfig.put("password", credentials);
        bindConfig.put("authentication", "simple");
        DirContext context = null;
        try {
            context = open(bindConfig, bindConfig);
            ObjectNode output = mapper.createObjectNode();
            output.put("authenticated", true);
            output.put("principal", principal);
            return StepResult.ok(output);
        } catch (Exception ex) {
            ObjectNode output = mapper.createObjectNode();
            output.put("authenticated", false);
            output.put("principal", principal);
            if (step.path("acceptInvalidCredentials").asBoolean(false)) {
                return StepResult.ok(output);
            }
            return StepResult.fail("Authentication failed", output);
        } finally {
            close(context);
        }
    }

    private StepResult add(JsonNode connectionConfig, JsonNode step) throws NamingException {
        String dn = required(step, "dn");
        DirContext context = null;
        try {
            context = open(connectionConfig, connectionConfig);
            context.createSubcontext(dn, toAttributes(step.get("attributes")));
        } finally {
            close(context);
        }
        ObjectNode output = mapper.createObjectNode();
        output.put("dn", dn);
        output.put("created", true);
        return StepResult.ok(output);
    }

    private StepResult modify(JsonNode connectionConfig, JsonNode step) throws NamingException {
        String dn = required(step, "dn");
        JsonNode modifications = step.get("modifications");
        if (modifications == null || !modifications.isArray() || modifications.isEmpty()) {
            throw new IllegalArgumentException("modify requires a non-empty modifications array");
        }
        List<ModificationItem> items = new ArrayList<>();
        for (JsonNode modification : modifications) {
            int type = switch (modification.path("operation").asText("replace").toLowerCase(Locale.ROOT)) {
                case "add" -> DirContext.ADD_ATTRIBUTE;
                case "remove", "delete" -> DirContext.REMOVE_ATTRIBUTE;
                default -> DirContext.REPLACE_ATTRIBUTE;
            };
            items.add(new ModificationItem(type, toAttribute(modification.path("attribute").asText(null), modification.get("values"), modification.get("value"))));
        }
        DirContext context = null;
        try {
            context = open(connectionConfig, connectionConfig);
            context.modifyAttributes(dn, items.toArray(ModificationItem[]::new));
        } finally {
            close(context);
        }
        ObjectNode output = mapper.createObjectNode();
        output.put("dn", dn);
        output.put("modified", true);
        return StepResult.ok(output);
    }

    private StepResult delete(JsonNode connectionConfig, JsonNode step) throws NamingException {
        String dn = required(step, "dn");
        DirContext context = null;
        try {
            context = open(connectionConfig, connectionConfig);
            context.destroySubcontext(dn);
        } finally {
            close(context);
        }
        ObjectNode output = mapper.createObjectNode();
        output.put("dn", dn);
        output.put("deleted", true);
        return StepResult.ok(output);
    }

    private StepResult compare(JsonNode connectionConfig, JsonNode step) throws NamingException {
        String dn = required(step, "dn");
        String attribute = required(step, "attribute");
        String value = step.path("value").asText("");
        SearchControls controls = new SearchControls();
        controls.setSearchScope(SearchControls.OBJECT_SCOPE);
        String filter = "(" + attribute + "=" + LdapFilters.escape(value) + ")";
        DirContext context = null;
        try {
            context = open(connectionConfig, connectionConfig);
            NamingEnumeration<SearchResult> results = context.search(dn, filter, controls);
            boolean matched = results.hasMore();
            results.close();
            ObjectNode output = mapper.createObjectNode();
            output.put("dn", dn);
            output.put("attribute", attribute);
            output.put("matched", matched);
            return StepResult.ok(output);
        } finally {
            close(context);
        }
    }

    private DirContext open(JsonNode connectionConfig, JsonNode bindConfig) throws NamingException {
        Hashtable<String, Object> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, providerUrl(connectionConfig));
        String authentication = bindConfig.path("authentication").asText(connectionConfig.path("authentication").asText("simple"));
        env.put(Context.SECURITY_AUTHENTICATION, authentication);
        if (!"none".equalsIgnoreCase(authentication)) {
            String principal = firstNonBlank(
                    bindConfig.path("bindDn").asText(null),
                    bindConfig.path("username").asText(null),
                    connectionConfig.path("bindDn").asText(null),
                    connectionConfig.path("username").asText(null));
            String password = firstNonBlank(bindConfig.path("password").asText(null), connectionConfig.path("password").asText(null));
            if (principal == null || password == null) {
                throw new IllegalArgumentException("JNDI bind requires bindDn or username, plus password");
            }
            env.put(Context.SECURITY_PRINCIPAL, principal);
            env.put(Context.SECURITY_CREDENTIALS, password);
        }
        int timeoutMs = connectionConfig.path("timeoutMs").asInt(properties.getDefaultTimeoutMs());
        int connectTimeoutMs = connectionConfig.path("connectTimeoutMs").asInt(timeoutMs);
        env.put("com.sun.jndi.ldap.connect.timeout", String.valueOf(connectTimeoutMs));
        env.put("com.sun.jndi.ldap.read.timeout", String.valueOf(timeoutMs));
        env.put(Context.REFERRAL, connectionConfig.path("referral").asText("ignore"));
        if (connectionConfig.path("ssl").asBoolean(providerUrl(connectionConfig).startsWith("ldaps://"))) {
            env.put(Context.SECURITY_PROTOCOL, "ssl");
        }
        return new InitialDirContext(env);
    }

    private String providerUrl(JsonNode config) {
        String providerUrl = config.path("providerUrl").asText(null);
        if (providerUrl != null && !providerUrl.isBlank()) {
            java.net.URI uri = java.net.URI.create(providerUrl);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("ldap") && !scheme.equals("ldaps")) {
                throw new IllegalArgumentException("providerUrl must start with ldap:// or ldaps://");
            }
            if (uri.getUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("providerUrl host is required");
            }
            return providerUrl;
        }
        String host = required(config, "host");
        if (!host.matches("[A-Za-z0-9._:\\[\\]-]+")) {
            throw new IllegalArgumentException("Invalid JNDI host");
        }
        boolean ssl = config.path("ssl").asBoolean(false);
        int port = config.path("port").asInt(ssl ? 636 : 389);
        return (ssl ? "ldaps://" : "ldap://") + host + ":" + port;
    }

    private ObjectNode entry(SearchResult result) throws NamingException {
        ObjectNode entry = mapper.createObjectNode();
        String dn = result.getNameInNamespace();
        entry.put("dn", dn == null || dn.isBlank() ? result.getName() : dn);
        entry.set("attributes", attributes(result.getAttributes()));
        return entry;
    }

    private ObjectNode attributes(Attributes attributes) throws NamingException {
        ObjectNode node = mapper.createObjectNode();
        if (attributes == null) {
            return node;
        }
        NamingEnumeration<? extends Attribute> all = attributes.getAll();
        while (all.hasMore()) {
            Attribute attribute = all.next();
            ArrayNode values = mapper.createArrayNode();
            NamingEnumeration<?> enumeration = attribute.getAll();
            while (enumeration.hasMore()) {
                values.add(mapper.valueToTree(attributeValue(enumeration.next())));
            }
            if (values.size() == 1) {
                node.set(attribute.getID(), values.get(0));
            } else {
                node.set(attribute.getID(), values);
            }
        }
        return node;
    }

    private Object attributeValue(Object value) {
        if (value instanceof byte[] bytes) {
            return Base64.getEncoder().encodeToString(bytes);
        }
        return value == null ? null : String.valueOf(value);
    }

    private Attributes toAttributes(JsonNode attributes) {
        if (attributes == null || !attributes.isObject() || attributes.isEmpty()) {
            throw new IllegalArgumentException("attributes object is required");
        }
        BasicAttributes result = new BasicAttributes(true);
        Iterator<String> names = attributes.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            result.put(toAttribute(name, attributes.get(name), null));
        }
        return result;
    }

    private Attribute toAttribute(String name, JsonNode values, JsonNode single) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("attribute name is required");
        }
        BasicAttribute attribute = new BasicAttribute(name);
        if (values != null && values.isArray()) {
            values.forEach(value -> attribute.add(value.asText()));
        } else if (values != null && !values.isNull()) {
            attribute.add(values.asText());
        } else if (single != null && !single.isNull()) {
            attribute.add(single.asText());
        }
        return attribute;
    }

    private String[] attributeNames(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        node.forEach(item -> names.add(item.asText()));
        return names.toArray(String[]::new);
    }

    private int scope(String scope) {
        return switch (scope.toLowerCase(Locale.ROOT)) {
            case "object", "base" -> SearchControls.OBJECT_SCOPE;
            case "one", "onelevel" -> SearchControls.ONELEVEL_SCOPE;
            default -> SearchControls.SUBTREE_SCOPE;
        };
    }

    private String required(JsonNode node, String field) {
        String value = node.path(field).asText(null);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + field);
        }
        if (value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value;
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private String message(Exception ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    private void close(DirContext context) {
        if (context == null) {
            return;
        }
        try {
            context.close();
        } catch (NamingException ignored) {
        }
    }
}
