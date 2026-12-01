package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.mongo.protocol.OpMsg;
import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import org.bson.BsonDocument;
import org.bson.BsonValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The {@code before} phase: replaces the {@code transform()} calls of a request by their tokens, then
 * protects what the request writes into a configured collection and the values its filters compare
 * with protected fields.
 */
public final class RequestTransformer {

    private static final String LABEL = "MongoDB gateway 'before'";
    private static final byte[] TRANSFORM = "transform".getBytes(StandardCharsets.US_ASCII);

    /** The commands answered like a hello. */
    static final Set<String> HELLO_COMMANDS = Set.of("hello", "ismaster");

    private final EndPointTransformer transformer;
    private final Supplier<Rules> rules;

    public RequestTransformer(EndPointTransformer transformer, Supplier<Rules> rules) {
        this.transformer = transformer;
        this.rules = rules;
    }

    /**
     * Transform an OP_MSG request in place, marking it modified when it changed.
     *
     * @return what its reply needs
     * @throws GatewayRefusal when the request cannot be sent: it is answered with an error
     * @throws TransformException when the transformer fails
     */
    public RequestContext transform(OpMsg message) throws GatewayRefusal, TransformException {
        BsonDocument body = message.body();
        if (body.isEmpty()) {
            return new RequestContext("", null, null, null, false, false);
        }
        String command = body.getFirstKey();
        String database = body.isString("$db") ? body.getString("$db").getValue() : null;
        String lower = command.toLowerCase(Locale.ROOT);
        if (HELLO_COMMANDS.contains(lower)) {
            if (HelloRewriter.rewriteRequest(body)) {
                message.markModified();
            }
            return RequestContext.hello(database, false);
        }
        Rules current = rules.get();
        Set<BsonValue> produced = Collections.newSetFromMap(new IdentityHashMap<>());
        if (contains(message.original().bytes(), TRANSFORM)) {
            TransformBatch functions = new TransformBatch();
            TransformFunctions.plan(body, current, functions, produced);
            for (OpMsg.Sequence sequence : message.sequences().values()) {
                for (BsonDocument document : sequence.documents()) {
                    TransformFunctions.plan(document, current, functions, produced);
                }
            }
            if (!functions.isEmpty()) {
                functions.run(transformer);
                message.markModified();
            }
        }
        String collection = body.get(command) != null && body.get(command).isString()
                ? body.getString(command).getValue() : null;
        RequestContext context = new RequestContext(command, database, collection,
                body.isString("key") ? body.getString("key").getValue() : null, false, false);
        TransformBatch batch = new TransformBatch();
        if (lower.equals("bulkwrite")) {
            bulkWrite(message, current, batch, produced);
        } else {
            Rules.Collection rules = current.find(database, collection);
            PhaseConfig before = rules == null ? null : rules.before();
            if (before != null) {
                plan(lower, message, rules, new Planner(transformer, batch, before, rules.secretsManager, "Protect", LABEL,
                        produced));
            }
        }
        if (!batch.isEmpty()) {
            batch.run(transformer);
            message.markModified();
        }
        return context;
    }

    private static void plan(String command, OpMsg message, Rules.Collection rules, Planner planner)
            throws TransformException, GatewayRefusal {
        BsonDocument body = message.body();
        switch (command) {
            case "insert" -> {
                for (BsonDocument document : documents(message, "documents")) {
                    planner.document(document, rules);
                }
            }
            case "update" -> {
                for (BsonDocument update : documents(message, "updates")) {
                    filter(planner, update, "q", rules);
                    if (update.containsKey("u")) {
                        planner.update(update.get("u"), rules);
                    }
                }
            }
            case "delete" -> {
                for (BsonDocument delete : documents(message, "deletes")) {
                    filter(planner, delete, "q", rules);
                }
            }
            case "findandmodify" -> {
                filter(planner, body, "query", rules);
                if (body.containsKey("update")) {
                    planner.update(body.get("update"), rules);
                }
            }
            case "find" -> filter(planner, body, "filter", rules);
            case "count", "distinct" -> filter(planner, body, "query", rules);
            case "aggregate" -> {
                if (body.isArray("pipeline")) {
                    for (BsonValue stage : body.getArray("pipeline")) {
                        if (!stage.isDocument() || stage.asDocument().isEmpty()) {
                            continue;
                        }
                        String name = stage.asDocument().getFirstKey();
                        if (name.equals("$match")) {
                            filter(planner, stage.asDocument(), "$match", rules);
                        } else if (!Set.of("$sort", "$limit", "$skip", "$sample").contains(name)) {
                            // The fields of the documents change from here: their names no longer match.
                            break;
                        }
                    }
                }
            }
            default -> {
                // Nothing written nor compared.
            }
        }
    }

    private static void filter(Planner planner, BsonDocument parent, String key, Rules.Collection rules)
            throws TransformException {
        if (parent.isDocument(key)) {
            planner.filter(parent.getDocument(key), rules);
        }
    }

    /** The documents of an array of the body, or of the document sequence of that name. */
    private static List<BsonDocument> documents(OpMsg message, String name) {
        List<BsonDocument> documents = new ArrayList<>();
        if (message.body().isArray(name)) {
            message.body().getArray(name).stream().filter(BsonValue::isDocument).forEach(v -> documents.add(v.asDocument()));
        }
        OpMsg.Sequence sequence = message.sequence(name);
        if (sequence != null) {
            documents.addAll(sequence.documents());
        }
        return documents;
    }

    /** The bulkWrite command of MongoDB 8: operations on several namespaces, by index into nsInfo. */
    private void bulkWrite(OpMsg message, Rules current, TransformBatch batch, Set<BsonValue> produced)
            throws TransformException, GatewayRefusal {
        List<BsonDocument> namespaces = documents(message, "nsInfo");
        List<Planner> planners = new ArrayList<>();
        List<Rules.Collection> collectionRules = new ArrayList<>();
        for (BsonDocument info : namespaces) {
            Rules.Collection rules = info.isString("ns") ? current.find(info.getString("ns").getValue()) : null;
            PhaseConfig before = rules == null ? null : rules.before();
            collectionRules.add(before == null ? null : rules);
            planners.add(before == null ? null
                    : new Planner(transformer, batch, before, rules.secretsManager, "Protect", LABEL, produced));
        }
        for (BsonDocument operation : documents(message, "ops")) {
            if (operation.isEmpty()) {
                continue;
            }
            Map.Entry<String, BsonValue> first = operation.entrySet().iterator().next();
            if (!first.getValue().isNumber()) {
                continue;
            }
            int index = first.getValue().asNumber().intValue();
            if (index < 0 || index >= planners.size() || planners.get(index) == null) {
                continue;
            }
            Planner planner = planners.get(index);
            Rules.Collection rules = collectionRules.get(index);
            switch (first.getKey()) {
                case "insert" -> {
                    if (operation.isDocument("document")) {
                        planner.document(operation.getDocument("document"), rules);
                    }
                }
                case "update" -> {
                    filter(planner, operation, "filter", rules);
                    if (operation.containsKey("updateMods")) {
                        planner.update(operation.get("updateMods"), rules);
                    }
                }
                case "delete" -> filter(planner, operation, "filter", rules);
                default -> {
                    // Unknown operation: relayed as it is.
                }
            }
        }
    }

    /** @return whether the bytes hold the lower case ASCII needle, whatever its case in the bytes */
    static boolean contains(byte[] bytes, byte[] needle) {
        outer:
        for (int i = 0; i <= bytes.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if ((bytes[i + j] | 0x20) != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

}
