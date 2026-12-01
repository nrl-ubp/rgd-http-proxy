package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.sqlgateway.SqlTransformRewriter;
import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import com.ubp.rgd.proxy.transform.TransformException;
import com.ubp.rgd.proxy.transform.model.MappedValue;
import com.ubp.rgd.proxy.transform.model.ValueMapping;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonRegularExpression;
import org.bson.BsonString;
import org.bson.BsonValue;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The {@code transform()} calls a client writes in its requests, replaced by their token before the
 * request reaches the server:
 * <ul>
 *     <li>{@code {$transform: ['Person', 'LastName', 'CH', 'Dupont']}} and the string
 *     {@code "transform('Person', 'LastName', 'CH', 'Dupont')"} become the token;</li>
 *     <li>{@code {$transform_search: [...]}} and {@code "transform_search(...)"} become a regular
 *     expression matching the values starting with the first characters of the token.</li>
 * </ul>
 * The arguments are the RPS class, the RPS property, the jurisdiction and the text. The jurisdiction
 * is a label of the secrets manager mapping file, selecting the secrets manager to protect with; an
 * empty one selects the {@code secrets-manager} of the {@code transform-function} section, then the
 * default of the mapping file.
 */
final class TransformFunctions {

    static final String OPERATOR = "$transform";
    static final String SEARCH_OPERATOR = "$transform_search";
    private static final String LABEL = "MongoDB gateway 'transform-function'";

    private TransformFunctions() {
    }

    /**
     * Plan the calls found anywhere in a document.
     *
     * @param produced receives the values the calls are replaced with, so that they are not protected again
     */
    static void plan(BsonDocument document, Rules rules, TransformBatch batch, Set<BsonValue> produced)
            throws GatewayRefusal {
        for (Map.Entry<String, BsonValue> entry : document.entrySet()) {
            String key = entry.getKey();
            planValue(entry.getValue(), rules, batch, produced, replacement -> document.put(key, replacement));
        }
    }

    private static void planValue(BsonValue value, Rules rules, TransformBatch batch, Set<BsonValue> produced,
                                  Consumer<BsonValue> writer) throws GatewayRefusal {
        if (value.isDocument()) {
            BsonDocument document = value.asDocument();
            if (document.size() == 1 && (document.containsKey(OPERATOR) || document.containsKey(SEARCH_OPERATOR))) {
                boolean search = document.containsKey(SEARCH_OPERATOR);
                Call call = operatorCall(document.get(search ? SEARCH_OPERATOR : OPERATOR), search);
                add(call, rules, batch, produced, writer);
                return;
            }
            plan(document, rules, batch, produced);
        } else if (value.isArray()) {
            BsonArray array = value.asArray();
            for (int i = 0; i < array.size(); i++) {
                int index = i;
                planValue(array.get(i), rules, batch, produced, replacement -> array.set(index, replacement));
            }
        } else if (value.isString()) {
            Call call = stringCall(value.asString().getValue());
            if (call != null) {
                add(call, rules, batch, produced, writer);
            }
        }
    }

    private record Call(String className, String propertyName, String jurisdiction, String text, boolean search) {
    }

    private static Call operatorCall(BsonValue arguments, boolean search) throws GatewayRefusal {
        String name = search ? SEARCH_OPERATOR : OPERATOR;
        if (!arguments.isArray() || arguments.asArray().size() != 4
                || arguments.asArray().stream().anyMatch(argument -> !argument.isString())) {
            throw new GatewayRefusal(name + " takes 4 strings: [rps class, rps property, jurisdiction, text], as in"
                    + " {" + name + ": ['Person', 'LastName', 'CH', 'Dupont']}");
        }
        List<BsonValue> values = arguments.asArray().getValues();
        return checked(new Call(values.get(0).asString().getValue(), values.get(1).asString().getValue(),
                values.get(2).asString().getValue(), values.get(3).asString().getValue(), search), name);
    }

    /** @return the call a string is made of, {@code null} when it is not one */
    static Call stringCall(String value) throws GatewayRefusal {
        String text = value.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith(SqlTransformRewriter.FUNCTION_NAME + "(") || lower.startsWith(SqlTransformRewriter.SEARCH_FUNCTION_NAME + "("))
                || !text.endsWith(")")) {
            return null;
        }
        List<SqlTransformRewriter.FunctionCall> calls;
        try {
            calls = SqlTransformRewriter.findCalls(text);
        } catch (SqlTransformRewriter.SqlTransformSyntaxException e) {
            throw new GatewayRefusal(e.getMessage());
        }
        if (calls.size() != 1 || calls.get(0).start() != 0 || calls.get(0).end() != text.length()) {
            throw new GatewayRefusal("A transform() string must hold a single call and nothing else: " + text);
        }
        SqlTransformRewriter.FunctionCall call = calls.get(0);
        return checked(new Call(call.className(), call.propertyName(), call.jurisdiction(), call.text(), call.isSearch()),
                call.functionName());
    }

    private static Call checked(Call call, String name) throws GatewayRefusal {
        if (call.className().isBlank() || call.propertyName().isBlank()) {
            throw new GatewayRefusal(name + ": the rps class and property cannot be empty");
        }
        return call;
    }

    private static void add(Call call, Rules rules, TransformBatch batch, Set<BsonValue> produced,
                            Consumer<BsonValue> writer) throws GatewayRefusal {
        PhaseConfig phase = rules.transformFunction();
        if (!phase.isActive()) {
            throw new GatewayRefusal("The request uses $transform / transform() but the 'transform-function' section of"
                    + " the MongoDB gateway configuration is not active");
        }
        UUID secretsManager;
        try {
            secretsManager = rules.functionSecretsManager(call.jurisdiction());
        } catch (IllegalArgumentException e) {
            throw new GatewayRefusal("The jurisdiction '" + call.jurisdiction() + "' of a transform() call names no secrets"
                    + " manager: " + e.getMessage());
        }
        MappedValue value = new MappedValue(new ValueMapping(call.className(), call.propertyName()), call.text());
        batch.add(phase, secretsManager, "Protect", LABEL, new TransformBatch.Slot() {
            @Override
            public List<MappedValue> values() {
                return List.of(value);
            }

            @Override
            public void apply() throws TransformException {
                String token = value.getTransformed();
                if (token == null) {
                    throw new TransformException("transform() returned no value"
                            + (value.getError() != null ? ": " + value.getError() : ""));
                }
                BsonValue replacement = call.search() ? new BsonRegularExpression("^" + quote(prefix(token)))
                        : new BsonString(token);
                produced.add(replacement);
                writer.accept(replacement);
            }
        });
    }

    private static String prefix(String token) {
        return token.length() <= SqlTransformRewriter.SEARCH_PREFIX_LENGTH ? token
                : token.substring(0, SqlTransformRewriter.SEARCH_PREFIX_LENGTH);
    }

    /** Escape the characters a regular expression would interpret. */
    static String quote(String text) {
        StringBuilder quoted = new StringBuilder(text.length() + 8);
        for (char c : text.toCharArray()) {
            if ("\\^$.|?*+()[]{}".indexOf(c) >= 0) {
                quoted.append('\\');
            }
            quoted.append(c);
        }
        return quoted.toString();
    }
}
