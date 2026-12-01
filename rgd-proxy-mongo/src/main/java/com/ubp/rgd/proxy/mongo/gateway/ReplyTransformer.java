package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.mongo.protocol.OpMsg;
import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;

import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The {@code after} phase: unprotects the documents a server returns from a configured collection, in
 * the batches of a cursor ({@code find}, {@code aggregate}, {@code getMore}), the document of a
 * {@code findAndModify}, and the values of a {@code distinct}.
 */
public final class ReplyTransformer {

    private static final String LABEL = "MongoDB gateway 'after'";
    private static final Set<String> CURSOR_COMMANDS = Set.of("find", "aggregate", "getmore");

    private final EndPointTransformer transformer;
    private final Supplier<Rules> rules;

    public ReplyTransformer(EndPointTransformer transformer, Supplier<Rules> rules) {
        this.transformer = transformer;
        this.rules = rules;
    }

    /** @return whether the reply to this request may have to be processed */
    public boolean concerns(RequestContext context) {
        if (context.hello()) {
            return true;
        }
        String command = context.command().toLowerCase(Locale.ROOT);
        return CURSOR_COMMANDS.contains(command) || command.equals("findandmodify") || command.equals("distinct");
    }

    /** Transform a reply in place, marking it modified when it changed. */
    public void transform(OpMsg reply, RequestContext context) throws TransformException {
        BsonDocument body = reply.body();
        if (context.hello()) {
            if (HelloRewriter.rewriteReply(body)) {
                reply.markModified();
            }
            return;
        }
        if (!isOk(body)) {
            return;
        }
        Rules current = rules.get();
        TransformBatch batch = new TransformBatch();
        String command = context.command().toLowerCase(Locale.ROOT);
        if (CURSOR_COMMANDS.contains(command) && body.isDocument("cursor")) {
            BsonDocument cursor = body.getDocument("cursor");
            Rules.Collection collection = cursor.isString("ns") ? current.find(cursor.getString("ns").getValue()) : null;
            Planner planner = planner(collection, batch);
            if (planner != null) {
                for (String name : new String[]{"firstBatch", "nextBatch"}) {
                    if (cursor.isArray(name)) {
                        for (BsonValue document : cursor.getArray(name)) {
                            if (document.isDocument()) {
                                planner.document(document.asDocument(), collection);
                            }
                        }
                    }
                }
            }
        } else if (command.equals("findandmodify") && body.isDocument("value")) {
            Rules.Collection collection = current.find(context.database(), context.collection());
            Planner planner = planner(collection, batch);
            if (planner != null) {
                planner.document(body.getDocument("value"), collection);
            }
        } else if (command.equals("distinct") && body.isArray("values") && context.key() != null) {
            Rules.Collection collection = current.find(context.database(), context.collection());
            Planner planner = planner(collection, batch);
            if (planner != null) {
                BsonArray values = body.getArray("values");
                String field = Planner.updateField(context.key());
                for (int i = 0; i < values.size(); i++) {
                    int index = i;
                    planner.dotted(values.get(i), field, collection, replacement -> values.set(index, replacement));
                }
            }
        }
        if (!batch.isEmpty()) {
            batch.run(transformer);
            reply.markModified();
        }
    }

    private Planner planner(Rules.Collection collection, TransformBatch batch) {
        PhaseConfig after = collection == null ? null : collection.after();
        // No secrets manager: the one that created each token is used.
        return after == null ? null : new Planner(transformer, batch, after, null, "Unprotect", LABEL, null);
    }

    private static boolean isOk(BsonDocument body) {
        BsonValue ok = body.get("ok");
        return ok != null && ok.isNumber() && ok.asNumber().doubleValue() == 1.0;
    }
}
