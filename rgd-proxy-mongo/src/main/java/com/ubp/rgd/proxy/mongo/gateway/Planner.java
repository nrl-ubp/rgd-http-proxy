package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Locates the values of a request or a reply to transform, and adds them to a batch: in whole
 * documents (through the configured JSON paths), in query filters and in update operators (through
 * the fields the paths name).
 */
final class Planner {

    private static final Logger LOG = LoggerFactory.getLogger(Planner.class);

    /** Comparison operators whose operand is a value of the field. */
    private static final Set<String> VALUE_OPERATORS = Set.of("$eq", "$ne");
    /** Comparison operators whose operand is an array of values of the field. */
    private static final Set<String> ARRAY_OPERATORS = Set.of("$in", "$nin", "$all");
    /** Operators that do not compare a value of the field. */
    private static final Set<String> NEUTRAL_OPERATORS = Set.of("$exists", "$type", "$size", "$options");
    private static final Set<String> LOGICAL_OPERATORS = Set.of("$and", "$or", "$nor");
    /** Update operators that only remove values: nothing clear can be written with them. */
    private static final Set<String> REMOVING_OPERATORS = Set.of("$unset", "$pull", "$pullAll", "$pop");

    private final EndPointTransformer transformer;
    private final TransformBatch batch;
    private final PhaseConfig phase;
    private final UUID secretsManager;
    private final String defaultAction;
    private final String label;
    private final String action;
    /** Values not to transform: those the transform() calls produced. */
    private final Set<BsonValue> skipped;

    /**
     * @param secretsManager the secrets manager to protect with; {@code null} when unprotecting, the one of each
     *                       token being used
     */
    Planner(EndPointTransformer transformer, TransformBatch batch, PhaseConfig phase, UUID secretsManager,
            String defaultAction, String label, Set<BsonValue> skipped) {
        this.transformer = transformer;
        this.batch = batch;
        this.phase = phase;
        this.secretsManager = secretsManager;
        this.defaultAction = defaultAction;
        this.label = label;
        this.action = TransformBatch.actionOf(phase, defaultAction);
        this.skipped = skipped == null ? Collections.newSetFromMap(new IdentityHashMap<>()) : skipped;
    }

    /** A whole document: every value its configured paths point to. */
    void document(BsonDocument document, Rules.Collection rules) throws TransformException {
        for (Rules.Entry entry : rules.entries) {
            for (BsonPaths.Location location : BsonPaths.locate(document, entry.path())) {
                leafOrArray(location.value(), entry, location.writer());
            }
        }
    }

    /** A value, or each value of an array of values. */
    private void leafOrArray(BsonValue value, Rules.Entry entry, Consumer<BsonValue> writer) throws TransformException {
        if (value.isArray()) {
            BsonArray array = value.asArray();
            for (int i = 0; i < array.size(); i++) {
                int index = i;
                leaf(array.get(i), entry, replacement -> array.set(index, replacement));
            }
        } else {
            leaf(value, entry, writer);
        }
    }

    private void leaf(BsonValue value, Rules.Entry entry, Consumer<BsonValue> writer) throws TransformException {
        if (skipped.contains(value)) {
            return;
        }
        TransformBatch.Slot slot = LeafPlans.plan(value, entry.config(), action, transformer, writer);
        if (slot != null) {
            batch.add(phase, secretsManager, defaultAction, label, slot);
        }
    }

    /**
     * A query filter: the values compared with a protected field are protected the same way, so that
     * the query finds the stored tokens. Only the equality comparisons can: {@code {field: value}},
     * {@code $eq}, {@code $ne}, {@code $in}, {@code $nin}, {@code $all}, inside {@code $and},
     * {@code $or}, {@code $nor}, {@code $not} and {@code $elemMatch}.
     */
    void filter(BsonDocument filter, Rules.Collection rules) throws TransformException {
        filter(filter, rules, "");
    }

    private void filter(BsonDocument filter, Rules.Collection rules, String prefix) throws TransformException {
        for (Map.Entry<String, BsonValue> field : filter.entrySet()) {
            String key = field.getKey();
            BsonValue value = field.getValue();
            if (LOGICAL_OPERATORS.contains(key) && value.isArray()) {
                for (BsonValue clause : value.asArray()) {
                    if (clause.isDocument()) {
                        filter(clause.asDocument(), rules, prefix);
                    }
                }
                continue;
            }
            if (key.startsWith("$")) {
                continue;
            }
            String name = prefix + key;
            Rules.Entry entry = rules.field(name);
            if (entry == null) {
                if (value.isDocument() && value.asDocument().containsKey("$elemMatch")
                        && value.asDocument().get("$elemMatch").isDocument()) {
                    filter(value.asDocument().getDocument("$elemMatch"), rules, name + ".");
                } else {
                    parentEquality(value, name, rules);
                }
                continue;
            }
            condition(value, entry, replacement -> filter.put(key, replacement));
        }
    }

    private void condition(BsonValue value, Rules.Entry entry, Consumer<BsonValue> writer) throws TransformException {
        if (value.isDocument() && isOperatorDocument(value.asDocument())) {
            BsonDocument operators = value.asDocument();
            for (Map.Entry<String, BsonValue> operator : operators.entrySet()) {
                String name = operator.getKey();
                BsonValue operand = operator.getValue();
                if (VALUE_OPERATORS.contains(name)) {
                    leafOrArray(operand, entry, replacement -> operators.put(name, replacement));
                } else if (ARRAY_OPERATORS.contains(name) && operand.isArray()) {
                    leafOrArray(operand, entry, null);
                } else if (name.equals("$not") && operand.isDocument()) {
                    condition(operand, entry, replacement -> operators.put(name, replacement));
                } else if (!NEUTRAL_OPERATORS.contains(name)) {
                    LOG.debug("The {} operator on the protected field {} compares with a clear value; use"
                            + " $transform_search for a prefix search", name, entry.field());
                }
            }
        } else if (!value.isDocument()) {
            leafOrArray(value, entry, writer);
        }
    }

    /**
     * The equality of a whole document holding protected fields, such as {@code {address: {city: 'x'}}}:
     * an upsert copies it into the document it inserts.
     */
    private void parentEquality(BsonValue value, String field, Rules.Collection rules) throws TransformException {
        if (rules.below(field).isEmpty()) {
            return;
        }
        if (value.isDocument() && isOperatorDocument(value.asDocument())) {
            for (Map.Entry<String, BsonValue> operator : value.asDocument().entrySet()) {
                if (VALUE_OPERATORS.contains(operator.getKey()) || ARRAY_OPERATORS.contains(operator.getKey())) {
                    dotted(operator.getValue(), field, rules, null);
                }
            }
        } else if (value.isDocument() || value.isArray()) {
            dotted(value, field, rules, null);
        }
    }

    private static boolean isOperatorDocument(BsonDocument document) {
        return !document.isEmpty() && document.keySet().iterator().next().startsWith("$");
    }

    /**
     * An update: a replacement document, or update operators. An aggregation pipeline cannot be
     * protected and is refused.
     */
    void update(BsonValue update, Rules.Collection rules) throws TransformException, GatewayRefusal {
        if (update.isArray()) {
            if (!rules.entries.isEmpty()) {
                throw new GatewayRefusal("An update made of an aggregation pipeline cannot be protected by the gateway;"
                        + " use update operators ($set...) or a replacement document");
            }
            return;
        }
        if (!update.isDocument()) {
            return;
        }
        BsonDocument document = update.asDocument();
        if (!isOperatorDocument(document)) {
            document(document, rules);
            return;
        }
        for (Map.Entry<String, BsonValue> operator : document.entrySet()) {
            String name = operator.getKey();
            if (!operator.getValue().isDocument()) {
                continue;
            }
            BsonDocument fields = operator.getValue().asDocument();
            switch (name) {
                case "$set", "$setOnInsert", "$min", "$max" -> {
                    for (Map.Entry<String, BsonValue> field : fields.entrySet()) {
                        String key = field.getKey();
                        dotted(field.getValue(), updateField(key), rules, replacement -> fields.put(key, replacement));
                    }
                }
                case "$push", "$addToSet" -> {
                    for (Map.Entry<String, BsonValue> field : fields.entrySet()) {
                        String key = field.getKey();
                        BsonValue value = field.getValue();
                        if (value.isDocument() && value.asDocument().containsKey("$each")) {
                            BsonValue each = value.asDocument().get("$each");
                            if (each.isArray()) {
                                dottedElements(each.asArray(), updateField(key), rules);
                            }
                        } else {
                            dotted(value, updateField(key), rules, replacement -> fields.put(key, replacement));
                        }
                    }
                }
                default -> {
                    if (!REMOVING_OPERATORS.contains(name)) {
                        refuseOnProtectedFields(name, fields, rules);
                    }
                }
            }
        }
    }

    /**
     * The other operators ($inc, $mul, $bit, $currentDate, $rename...) would write a value the gateway
     * cannot protect: they are refused on a protected field.
     */
    private static void refuseOnProtectedFields(String operator, BsonDocument fields, Rules.Collection rules)
            throws GatewayRefusal {
        for (Map.Entry<String, BsonValue> field : fields.entrySet()) {
            List<String> targets = new ArrayList<>(List.of(updateField(field.getKey())));
            if (operator.equals("$rename") && field.getValue().isString()) {
                targets.add(updateField(field.getValue().asString().getValue()));
            }
            for (String target : targets) {
                if (rules.field(target) != null || !rules.below(target).isEmpty()) {
                    throw new GatewayRefusal("The " + operator + " update operator cannot be used on the protected field "
                            + target + ": the gateway cannot protect the value it would write. Use $set.");
                }
            }
        }
    }

    private void dottedElements(BsonArray array, String field, Rules.Collection rules) throws TransformException {
        for (int i = 0; i < array.size(); i++) {
            int index = i;
            dotted(array.get(i), field, rules, replacement -> array.set(index, replacement));
        }
    }

    /**
     * A value written at a field: the field itself is protected, or fields below it are.
     *
     * @param field the field in dotted notation, without positional operators nor indexes
     */
    void dotted(BsonValue value, String field, Rules.Collection rules, Consumer<BsonValue> writer) throws TransformException {
        Rules.Entry entry = rules.field(field);
        if (entry != null) {
            leafOrArray(value, entry, writer);
            return;
        }
        for (Rules.Entry below : rules.below(field)) {
            String rest = below.field().substring(field.length() + 1);
            descend(value, rest.split("\\."), 0, below);
        }
    }

    private void descend(BsonValue value, String[] path, int depth, Rules.Entry entry) throws TransformException {
        if (value.isArray()) {
            for (BsonValue element : value.asArray()) {
                descend(element, path, depth, entry);
            }
            return;
        }
        if (!value.isDocument()) {
            return;
        }
        BsonDocument document = value.asDocument();
        String key = path[depth];
        BsonValue child = document.get(key);
        if (child == null) {
            return;
        }
        if (depth == path.length - 1) {
            leafOrArray(child, entry, replacement -> document.put(key, replacement));
        } else {
            descend(child, path, depth + 1, entry);
        }
    }

    /** {@code addresses.$[].city}, {@code addresses.0.city} or {@code addresses.$.city} is {@code addresses.city}. */
    static String updateField(String key) {
        List<String> parts = new ArrayList<>();
        for (String part : key.split("\\.")) {
            if (part.equals("$") || part.startsWith("$[") || part.chars().allMatch(Character::isDigit) && !part.isEmpty()) {
                continue;
            }
            parts.add(part);
        }
        return String.join(".", parts);
    }
}
