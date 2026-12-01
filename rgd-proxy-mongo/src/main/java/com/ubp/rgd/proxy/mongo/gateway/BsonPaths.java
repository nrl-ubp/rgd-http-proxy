package com.ubp.rgd.proxy.mongo.gateway;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.Option;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The configured JSON paths applied to BSON documents: where they point in a document, and the field
 * they name in a query filter.
 */
final class BsonPaths {

    private static final Configuration PATH_LIST = Configuration.builder()
            .jsonProvider(new BsonJsonProvider())
            .options(Option.AS_PATH_LIST, Option.ALWAYS_RETURN_LIST, Option.SUPPRESS_EXCEPTIONS)
            .build();

    private BsonPaths() {
    }

    /** A value found in a document, and how to replace it. */
    record Location(String path, BsonValue value, Consumer<BsonValue> writer) {
    }

    /** @return the values a path points to in a document, with their concrete path */
    static List<Location> locate(BsonDocument document, JsonPath path) {
        List<Location> locations = new ArrayList<>();
        List<String> concrete = path.read(document, PATH_LIST);
        if (concrete == null) {
            return locations;
        }
        for (String concretePath : concrete) {
            Location location = resolve(document, concretePath);
            if (location != null) {
                locations.add(location);
            }
        }
        return locations;
    }

    /**
     * Follow a concrete path, as JsonPath writes them ({@code $['a'][0]['b']}), to its value.
     *
     * @return the location, {@code null} when the path does not lead to a value
     */
    static Location resolve(BsonDocument root, String concretePath) {
        List<Object> steps = parseConcrete(concretePath);
        if (steps == null || steps.isEmpty()) {
            return null;
        }
        BsonValue container = root;
        for (int i = 0; i < steps.size() - 1; i++) {
            container = child(container, steps.get(i));
            if (container == null) {
                return null;
            }
        }
        Object last = steps.get(steps.size() - 1);
        BsonValue value = child(container, last);
        if (value == null) {
            return null;
        }
        if (last instanceof String key && container instanceof BsonDocument document) {
            return new Location(concretePath, value, replacement -> document.put(key, replacement));
        }
        if (last instanceof Integer index && container instanceof BsonArray array) {
            return new Location(concretePath, value, replacement -> array.set(index, replacement));
        }
        return null;
    }

    private static BsonValue child(BsonValue container, Object step) {
        if (step instanceof String key && container instanceof BsonDocument document) {
            return document.get(key);
        }
        if (step instanceof Integer index && container instanceof BsonArray array && index >= 0 && index < array.size()) {
            return array.get(index);
        }
        return null;
    }

    /** @return the steps of {@code $['a'][0]['b']}: names and indexes; {@code null} when malformed */
    static List<Object> parseConcrete(String path) {
        if (path == null || !path.startsWith("$")) {
            return null;
        }
        List<Object> steps = new ArrayList<>();
        int i = 1;
        while (i < path.length()) {
            if (path.charAt(i) != '[') {
                return null;
            }
            i++;
            if (i < path.length() && path.charAt(i) == '\'') {
                StringBuilder name = new StringBuilder();
                i++;
                while (i < path.length() && path.charAt(i) != '\'') {
                    if (path.charAt(i) == '\\' && i + 1 < path.length()) {
                        i++;
                    }
                    name.append(path.charAt(i++));
                }
                if (i + 1 >= path.length() || path.charAt(i + 1) != ']') {
                    return null;
                }
                steps.add(name.toString());
                i += 2;
            } else {
                int end = path.indexOf(']', i);
                if (end < 0) {
                    return null;
                }
                try {
                    steps.add(Integer.parseInt(path.substring(i, end)));
                } catch (NumberFormatException e) {
                    return null;
                }
                i = end + 1;
            }
        }
        return steps;
    }

    /**
     * The field a configured path names in a query filter, in MongoDB dotted notation:
     * {@code $.lastName} is {@code lastName}, {@code $.addresses[*].city} is {@code addresses.city}
     * (MongoDB looks into the arrays by itself), {@code $['a']['b']} is {@code a.b}.
     *
     * @return the field, or {@code null} for a path that names no single field (deep scan, filter...)
     */
    static String filterField(String jsonPath) {
        if (jsonPath == null || !jsonPath.startsWith("$")) {
            return null;
        }
        List<String> names = new ArrayList<>();
        int i = 1;
        while (i < jsonPath.length()) {
            char c = jsonPath.charAt(i);
            if (c == '.') {
                if (i + 1 < jsonPath.length() && jsonPath.charAt(i + 1) == '.') {
                    return null;
                }
                int end = i + 1;
                while (end < jsonPath.length() && jsonPath.charAt(end) != '.' && jsonPath.charAt(end) != '[') {
                    end++;
                }
                String name = jsonPath.substring(i + 1, end);
                if (name.isEmpty() || name.equals("*")) {
                    return null;
                }
                names.add(name);
                i = end;
            } else if (c == '[') {
                int end = jsonPath.indexOf(']', i);
                if (end < 0) {
                    return null;
                }
                String inside = jsonPath.substring(i + 1, end).trim();
                if (inside.equals("*")) {
                    // MongoDB traverses the arrays by itself.
                } else if (inside.matches("\\d+")) {
                    names.add(inside);
                } else if (inside.length() >= 2 && (inside.startsWith("'") && inside.endsWith("'")
                        || inside.startsWith("\"") && inside.endsWith("\""))) {
                    names.add(inside.substring(1, inside.length() - 1));
                } else {
                    return null;
                }
                i = end + 1;
            } else {
                return null;
            }
        }
        return names.isEmpty() ? null : String.join(".", names);
    }
}
