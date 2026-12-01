package com.ubp.rgd.proxy.mongo.gateway;

import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.ubp.rgd.proxy.rps.SimulatedRps;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real-server suite with the real RPS transformer and token resolver, in front of a simulated
 * engine writing the RPS token formats ({@link SimulatedRps}).
 */
class RpsRealServerTest extends MongoGatewayRealServerTest {

    private final SimulatedRps rps = new SimulatedRps();

    @Override
    EndPointTransformer transformer() {
        return rps.transformer();
    }

    /** RPS turns a number into a sequence token {@code -888...8888}, kept exactly in a Decimal128. */
    @Override
    Class<?> storedNumberType(Class<?> clearType) {
        return Decimal128.class;
    }

    /** RPS gives a number back as text: the narrowest exact type holds it. */
    @Override
    Class<?> readDecimalType() {
        return Double.class;
    }

    @Test
    void everyRpsTokenFormatIsStoredWhole() {
        persons.insertOne(person("Dupont", "Jean", "Geneva"));
        Document stored = storedPersons.find().first();
        assertTrue(stored.getString("lastName").matches("RG\\{Bx\\w{10}-AB}"), stored.getString("lastName"));
        assertTrue(stored.getString("email").matches("RG\\{\\w{12}}@example\\.com"), stored.getString("email"));
        assertTrue(stored.getString("notes").startsWith("RPSDOC+") && stored.getString("notes").endsWith("+RPSDOC"));
        Decimal128 salary = assertInstanceOf(Decimal128.class, stored.get("salary"));
        assertTrue(salary.bigDecimalValue().toPlainString().matches("-888\\d+\\.8888"), salary.toString());
        assertInstanceOf(Date.class, stored.get("birthDate"), "an RPS date token is a date");

        assertEquals(Set.of(TestSupport.CH), rps.calls.stream().filter(call -> call.action().equals("Protect"))
                .map(SimulatedRps.Call::secretsManager).collect(Collectors.toSet()),
                "the collection protects with its secrets manager label, CH");
        for (String field : List.of("lastName", "email", "notes")) {
            assertEquals(TestSupport.CH, rps.secretsManagerOf(stored.getString(field)), field);
        }
    }

    @Test
    void unprotectResolvesTheSecretsManagerOfEachToken() {
        persons.insertOne(person("Dupont", "Jean", "Geneva"));
        MongoCollection<Document> notes = client.getDatabase(it.database()).getCollection("notes");
        notes.drop();
        notes.insertOne(new Document("ch", "transform('Person', 'LastName', 'CH', 'Martin')")
                .append("lu", "transform('Person', 'LastName', 'LU', 'Martin')")
                .append("default", "transform('Person', 'LastName', '', 'Martin')"));
        Document note = directDatabase.getCollection("notes").find().first();
        assertEquals(TestSupport.CH, rps.secretsManagerOf(note.getString("ch")));
        assertEquals(TestSupport.LU, rps.secretsManagerOf(note.getString("lu")), "the jurisdiction argument selects LU");
        assertEquals(TestSupport.LU, rps.secretsManagerOf(note.getString("default")), "an empty one the default, LU");
        assertNotEquals(note.getString("ch"), note.getString("lu"));

        // A person stored with a token of another secrets manager, as data coming from another jurisdiction.
        storedPersons.insertOne(new Document("lastName", note.getString("lu")).append("firstName", "x"));
        rps.calls.clear();
        List<String> names = persons.find().into(new ArrayList<>()).stream().map(d -> d.getString("lastName")).sorted().toList();
        assertEquals(List.of("Dupont", "Martin"), names);
        Set<UUID> used = rps.calls.stream().filter(call -> call.action().equals("Unprotect"))
                .map(SimulatedRps.Call::secretsManager).collect(Collectors.toSet());
        assertEquals(Set.of(TestSupport.CH, TestSupport.LU), used, "one engine call per secrets manager of the tokens");

        MongoCommandException error = assertThrows(MongoCommandException.class, () -> notes.countDocuments(
                new Document("a", "transform('Person', 'LastName', 'XX', 'Martin')")));
        assertEquals(50000, error.getErrorCode());
    }

    @Test
    void aTokenThatCannotBeResolvedFailsTheReplyWithoutLeakingIt() {
        storedPersons.insertOne(new Document("lastName", "RG{Bx0000000000-AB}"));
        MongoCommandException error = assertThrows(MongoCommandException.class, () -> persons.find().first());
        assertEquals(50002, error.getErrorCode());
        assertFalse(error.getMessage().contains("RG{Bx0000000000-AB}"), error.getMessage());
    }
}
