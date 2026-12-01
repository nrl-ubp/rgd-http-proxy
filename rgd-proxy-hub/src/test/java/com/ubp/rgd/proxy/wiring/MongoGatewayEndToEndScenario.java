package com.ubp.rgd.proxy.wiring;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.junit.jupiter.api.Assumptions;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MongoDB gateway of the application, wired by CDI with the selected transformer and the secrets
 * manager mapping of the tests, in front of the MongoDB the application is configured with
 * ({@code proxy.mongo.backend.*}, {@code quarkus.mongodb.connection-string}).
 */
final class MongoGatewayEndToEndScenario {

    static final String DATABASE = "rgd_gateway_hub_it";
    private static final Date BIRTH = Date.from(Instant.parse("1980-05-17T08:30:00Z"));

    private MongoGatewayEndToEndScenario() {
    }

    /** The profile overrides: the gateway enabled, without TLS, with the transform config of the tests. */
    static Map<String, String> enable(Map<String, String> props) {
        props.put("proxy.mongo.enabled", "true");
        props.put("proxy.mongo.host", "localhost");
        props.put("proxy.mongo.tls.mode", "disabled");
        props.put("proxy.mongo.transform-config-file", "./src/test/resources/mongo_transform_config.json");
        return props;
    }

    /** Skip when the MongoDB behind the gateway is not reachable. */
    static void assumeReachable(com.mongodb.client.MongoClient direct) {
        try {
            direct.getDatabase("admin").runCommand(new Document("ping", 1));
        } catch (RuntimeException e) {
            Assumptions.abort("The MongoDB behind the gateway is not reachable: " + e.getMessage());
        }
    }

    /**
     * Write and read persons through the gateway.
     *
     * @param direct the MongoDB behind the gateway, to read what it stores
     * @return the stored person
     */
    static Document run(int port, MongoClient direct) {
        MongoDatabase stored = direct.getDatabase(DATABASE);
        stored.drop();
        try (MongoClient client = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString("mongodb://localhost:" + port + "/"))
                .applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(5, TimeUnit.SECONDS)).build())) {
            MongoCollection<Document> persons = client.getDatabase(DATABASE).getCollection("persons");
            persons.insertMany(List.of(
                    new Document("lastName", "Dupont").append("firstName", "Jean").append("birthDate", BIRTH),
                    new Document("lastName", "Martin").append("firstName", "Claire").append("birthDate", BIRTH)));

            Document storedDupont = stored.getCollection("persons").find().sort(new Document("_id", 1)).first();
            assertNotEquals("Dupont", storedDupont.getString("lastName"));
            assertNotEquals("Jean", storedDupont.getString("firstName"));

            Document read = persons.find(Filters.eq("lastName", "Dupont")).first();
            assertEquals("Jean", read.getString("firstName"), "the equality filter is protected");
            assertEquals(BIRTH, read.getDate("birthDate"), "the date and its time come back");
            assertEquals(2, persons.countDocuments());

            MongoCollection<Document> notes = client.getDatabase(DATABASE).getCollection("notes");
            notes.insertOne(new Document("ch", "transform('Person', 'ShortString', 'CH', 'Dupont')")
                    .append("lu", "transform('Person', 'ShortString', 'LU', 'Dupont')"));
            Document note = stored.getCollection("notes").find().first();
            assertEquals(storedDupont.getString("lastName"), note.getString("ch"),
                    "transform() with the jurisdiction of the collection gives its token");
            assertTrue(note.getString("lu").startsWith("RG{"), note.toJson());

            MongoCommandException error = assertThrows(MongoCommandException.class, () -> notes.countDocuments(
                    new Document("a", "transform('Person', 'ShortString', 'XX', 'Dupont')")));
            assertEquals(50000, error.getErrorCode());
            assertTrue(error.getErrorMessage().contains("XX"), "resolved by the secrets manager mapping of the application");
            return storedDupont;
        } finally {
            stored.drop();
        }
    }
}
