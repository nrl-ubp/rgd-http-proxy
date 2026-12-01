package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.mongo.config.MongoTransformConfig;
import com.ubp.rgd.proxy.mongo.config.MongoTransformConfigLoader;
import com.ubp.rgd.proxy.mongo.config.Namespaces;
import com.ubp.rgd.proxy.mongo.protocol.OpMsg;
import com.ubp.rgd.proxy.transform.model.ValueKind;
import org.bson.BsonDocument;
import org.bson.BsonRegularExpression;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlannerTest {

    private final Rules rules = new Rules(TestSupport.personsConfig("wdx1.persons"));
    private final RequestTransformer requests = TestSupport.requests(rules);

    private static String token(String clear, String property) throws Exception {
        return TestSupport.protect(clear, "Person", property, ValueKind.TEXT);
    }

    private OpMsg request(String json) {
        return parse(BsonDocument.parse(json));
    }

    private static OpMsg parse(BsonDocument body) {
        try {
            return OpMsg.parse(OpMsg.encode(1, 0, 0, body, null));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void filterFieldsAndNamespaces() {
        assertEquals("lastName", BsonPaths.filterField("$.lastName"));
        assertEquals("addresses.city", BsonPaths.filterField("$.addresses[*].city"));
        assertEquals("a.b", BsonPaths.filterField("$['a']['b']"));
        assertEquals("a.0.b", BsonPaths.filterField("$.a[0].b"));
        assertNull(BsonPaths.filterField("$..city"));
        assertNull(BsonPaths.filterField("$.addresses[?(@.type == 'home')].city"));
        assertEquals(List.of("a", 0, "b'c"), BsonPaths.parseConcrete("$['a'][0]['b\\'c']"));
        assertEquals("addresses.city", Planner.updateField("addresses.$[elem].city"));
        assertEquals("addresses.city", Planner.updateField("addresses.0.city"));
        assertTrue(Namespaces.matches("*.persons", "wdx1", "persons"));
        assertTrue(Namespaces.matches("wdx1.*", "wdx1", "system.profile"));
        assertFalse(Namespaces.matches("wdx1.persons", "wdx2", "persons"));
        assertEquals("wdx1", Namespaces.split("wdx1.a.b")[0]);
        assertEquals("a.b", Namespaces.split("wdx1.a.b")[1]);
    }

    @Test
    void everyEqualityOfAFilterIsProtected() throws Exception {
        OpMsg find = request("""
                {find: 'persons', $db: 'wdx1', filter: {
                    $or: [{lastName: 'Dupont'}, {lastName: {$in: ['Martin', 'Durand']}}],
                    firstName: {$ne: 'Jean'},
                    'addresses.city': {$not: {$eq: 'Geneva'}},
                    tags: {$all: ['vip']},
                    addresses: {$elemMatch: {city: 'Bern', zip: '3000'}},
                    age: {$gt: 30},
                    lastName2: 'untouched'}}""");
        RequestContext context = requests.transform(find);
        assertTrue(find.isModified());
        assertEquals("find", context.command());
        BsonDocument filter = find.body().getDocument("filter");
        assertEquals(token("Dupont", "LastName"), filter.getArray("$or").get(0).asDocument().getString("lastName").getValue());
        assertEquals(token("Durand", "LastName"), filter.getArray("$or").get(1).asDocument().getDocument("lastName")
                .getArray("$in").get(1).asString().getValue());
        assertEquals(token("Jean", "FirstName"), filter.getDocument("firstName").getString("$ne").getValue());
        assertEquals(token("Geneva", "City"), filter.getDocument("addresses.city").getDocument("$not").getString("$eq").getValue());
        assertEquals(token("vip", "Tag"), filter.getDocument("tags").getArray("$all").get(0).asString().getValue());
        assertEquals(token("Bern", "City"), filter.getDocument("addresses").getDocument("$elemMatch").getString("city").getValue());
        assertEquals("3000", filter.getDocument("addresses").getDocument("$elemMatch").getString("zip").getValue());
        assertEquals(30, filter.getDocument("age").getInt32("$gt").getValue(), "a range cannot be protected");
        assertEquals("untouched", filter.getString("lastName2").getValue());
    }

    @Test
    void updateOperatorsAndReplacementsAreProtected() throws Exception {
        OpMsg update = request("""
                {update: 'persons', $db: 'wdx1', updates: [
                  {q: {lastName: 'Dupont'}, u: {$set: {firstName: 'Jean', 'addresses.$[].city': 'Bern',
                       addresses: [{city: 'Sion', zip: '1950'}]}, $push: {tags: {$each: ['a', 'b']}}, $inc: {visits: 1}}},
                  {q: {}, u: {lastName: 'Martin', firstName: 'Claire', other: 'x'}}]}""");
        requests.transform(update);
        BsonDocument first = update.body().getArray("updates").get(0).asDocument();
        BsonDocument set = first.getDocument("u").getDocument("$set");
        assertEquals(token("Dupont", "LastName"), first.getDocument("q").getString("lastName").getValue());
        assertEquals(token("Jean", "FirstName"), set.getString("firstName").getValue());
        assertEquals(token("Bern", "City"), set.getString("addresses.$[].city").getValue());
        assertEquals(token("Sion", "City"), set.getArray("addresses").get(0).asDocument().getString("city").getValue());
        assertEquals("1950", set.getArray("addresses").get(0).asDocument().getString("zip").getValue());
        assertEquals(token("b", "Tag"), first.getDocument("u").getDocument("$push").getDocument("tags")
                .getArray("$each").get(1).asString().getValue());
        assertEquals(1, first.getDocument("u").getDocument("$inc").getInt32("visits").getValue(), "not a protected field");
        BsonDocument replacement = update.body().getArray("updates").get(1).asDocument().getDocument("u");
        assertEquals(token("Claire", "FirstName"), replacement.getString("firstName").getValue());
        assertEquals("x", replacement.getString("other").getValue());

        OpMsg pipeline = request("{update: 'persons', $db: 'wdx1', updates: [{q: {}, u: [{$set: {lastName: 'x'}}]}]}");
        assertThrows(GatewayRefusal.class, () -> requests.transform(pipeline));
        OpMsg otherPipeline = request("{update: 'others', $db: 'wdx1', updates: [{q: {}, u: [{$set: {lastName: 'x'}}]}]}");
        requests.transform(otherPipeline);
        assertFalse(otherPipeline.isModified(), "an unconfigured collection is relayed as it is");
    }

    @Test
    void operatorsWritingValuesAreProtectedOrRefused() throws Exception {
        OpMsg minMax = request("""
                {update: 'persons', $db: 'wdx1', updates: [{q: {addresses: {city: 'Paris', zip: '75001'}},
                  u: {$max: {firstName: 'Jean'}, $min: {lastName: 'Dupont'}, $inc: {visits: 1}}, upsert: true},
                  {q: {addresses: {$in: [{city: 'Lyon'}]}}, u: {$unset: {firstName: ''}}}]}""");
        requests.transform(minMax);
        BsonDocument first = minMax.body().getArray("updates").get(0).asDocument();
        assertEquals(token("Jean", "FirstName"), first.getDocument("u").getDocument("$max").getString("firstName").getValue());
        assertEquals(token("Dupont", "LastName"), first.getDocument("u").getDocument("$min").getString("lastName").getValue());
        assertEquals(token("Paris", "City"), first.getDocument("q").getDocument("addresses").getString("city").getValue(),
                "an upsert copies the equality of a parent document into the inserted document");
        assertEquals("75001", first.getDocument("q").getDocument("addresses").getString("zip").getValue());
        assertEquals(token("Lyon", "City"), minMax.body().getArray("updates").get(1).asDocument().getDocument("q")
                .getDocument("addresses").getArray("$in").get(0).asDocument().getString("city").getValue());

        for (String update : List.of("{$inc: {age: 1}}", "{$mul: {salary: 2}}", "{$currentDate: {birthDate: true}}",
                "{$rename: {nickname: 'firstName'}}", "{$bit: {'addresses.0.city': {and: 1}}}")) {
            GatewayRefusal refusal = assertThrows(GatewayRefusal.class, () -> requests.transform(
                    request("{update: 'persons', $db: 'wdx1', updates: [{q: {}, u: " + update + "}]}")), update);
            assertTrue(refusal.getMessage().contains("cannot be used on the protected field"), refusal.getMessage());
        }
    }

    @Test
    void transformCallsBecomeTokensAndRegexes() throws Exception {
        OpMsg find = request("""
                {find: 'notes', $db: 'wdx1', filter: {
                   a: {$transform: ['Person', 'LastName', 'CH', 'Dupont']},
                   b: "  transform('Person', 'LastName', 'CH', N'Dupont') ",
                   c: {$transform_search: ['Person', 'LastName', 'CH', 'Dupont']},
                   d: 'a transform() inside a sentence is text'}}""");
        requests.transform(find);
        BsonDocument filter = find.body().getDocument("filter");
        String token = token("Dupont", "LastName");
        assertEquals(token, filter.getString("a").getValue());
        assertEquals(token, filter.getString("b").getValue());
        BsonRegularExpression regex = assertInstanceOf(BsonRegularExpression.class, filter.get("c"));
        assertEquals("^" + TransformFunctions.quote(token.substring(0, 9)), regex.getPattern());
        assertTrue(java.util.regex.Pattern.compile(regex.getPattern()).matcher(token).find(), "the regex finds the token");
        assertFalse(java.util.regex.Pattern.compile(regex.getPattern()).matcher("x" + token).find(), "anchored");
        assertEquals("a transform() inside a sentence is text", filter.getString("d").getValue());

        OpMsg upper = request("{insert: 'notes', $db: 'wdx1', documents: [{a: \"TRANSFORM('Person', 'LastName', 'CH', 'Dupont')\"}]}");
        requests.transform(upper);
        assertEquals(token, upper.body().getArray("documents").get(0).asDocument().getString("a").getValue(),
                "the name of the function is not case sensitive");
        assertThrows(GatewayRefusal.class, () -> requests.transform(
                request("{find: 'notes', $db: 'wdx1', filter: {a: \"transform('Person', 'LastName')\"}}")));
        assertThrows(GatewayRefusal.class, () -> requests.transform(
                request("{find: 'notes', $db: 'wdx1', filter: {a: {$transform: ['Person', 'LastName', 'CH', 1]}}}")));
    }

    @Test
    void helloRequestsAndRepliesAreRewritten() throws Exception {
        OpMsg hello = request("{hello: 1, $db: 'admin', compression: ['zstd']}");
        assertTrue(requests.transform(hello).hello());
        assertFalse(hello.body().containsKey("compression"));
        assertThrows(GatewayRefusal.class, () -> requests.transform(request("{hello: 1, $db: 'admin', loadBalanced: true}")));

        OpMsg reply = request("{isWritablePrimary: true, setName: 'rs0', hosts: ['a:1', 'b:2'], primary: 'a:1', me: 'a:1',"
                + " maxWireVersion: 25, topologyVersion: {counter: 1}, compression: ['zstd'], ok: 1}");
        TestSupport.replies(rules).transform(reply, RequestContext.hello("admin", false));
        assertEquals(BsonDocument.parse("{isWritablePrimary: true, maxWireVersion: 25, topologyVersion: {counter: 1}, ok: 1}"),
                reply.body());
    }

    @Test
    void repliesAreUnprotected() throws Exception {
        String last = token("Dupont", "LastName");
        OpMsg cursor = request("{cursor: {id: 0, ns: 'wdx1.persons', firstBatch: [{lastName: '" + last + "', zip: 'x'}]}, ok: 1}");
        ReplyTransformer replies = TestSupport.replies(rules);
        replies.transform(cursor, new RequestContext("find", "wdx1", "persons", null, false, false));
        assertEquals("Dupont", cursor.body().getDocument("cursor").getArray("firstBatch").get(0).asDocument()
                .getString("lastName").getValue());

        OpMsg distinct = request("{values: ['" + last + "'], ok: 1}");
        replies.transform(distinct, new RequestContext("distinct", "wdx1", "persons", "lastName", false, false));
        assertEquals("Dupont", distinct.body().getArray("values").get(0).asString().getValue());

        OpMsg failed = request("{ok: 0, errmsg: 'x', cursor: {ns: 'wdx1.persons', firstBatch: [{lastName: '" + last + "'}]}}");
        replies.transform(failed, new RequestContext("find", "wdx1", "persons", null, false, false));
        assertFalse(failed.isModified(), "an error reply is relayed as it is");
    }

    @Test
    void theConfigurationFileIsValidated(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("mongo.json");
        Files.writeString(file, """
                {"transform-function": {"processing-context": {"Action": "Protect"}},
                 "collections": [{"collections": ["wdx1.persons"],
                   "before": {"processing-context": {"Action": "Protect"}},
                   "entity-transform-configs": [{"json-path": "$.lastName", "rps-class-name": "Person",
                                                 "rps-property-name": "LastName"}]}]}""");
        MongoTransformConfig config = MongoTransformConfigLoader.load(file.toString(), true);
        assertEquals(1, config.getCollections().size());
        assertTrue(config.find("wdx1.persons").isBeforeActive());
        assertFalse(config.find("wdx1.persons").isAfterActive(), "an absent phase is not performed");

        Files.writeString(file, "{\"collections\": [{\"collections\": [\"persons\"]}]}");
        assertThrows(IllegalStateException.class, () -> MongoTransformConfigLoader.load(file.toString(), true));
        assertEquals(0, MongoTransformConfigLoader.load(directory.resolve("missing.json").toString(), true)
                .getCollections().size());
    }
}
