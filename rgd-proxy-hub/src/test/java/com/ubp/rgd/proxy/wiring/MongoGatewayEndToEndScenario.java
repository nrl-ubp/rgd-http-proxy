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

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MongoDB gateway of the application, wired by CDI with the selected transformer and the secrets
 * manager mapping of the tests, in front of the MongoDB the application is configured with
 * ({@code proxy.mongo.backend.*}, {@code quarkus.mongodb.connection-string}).
 * <p>
 * That MongoDB is given by {@code src/test/resources/mongo-it.properties} ({@code mongo.it.host}, {@code port},
 * {@code username}, {@code password}, {@code auth-source}, {@code tls}, {@code tls-allow-invalid-certificates}),
 * each key overridable with a system property ({@code -Dmongo.it.password=...}) or an environment variable
 * ({@code MONGO_IT_PASSWORD}...).
 */
final class MongoGatewayEndToEndScenario {

    static final String DATABASE = "rgd_gateway_hub_it";
    private static final Date BIRTH = Date.from(Instant.parse("1980-05-17T08:30:00Z"));

    private static final Backend BACKEND = Backend.load();

    private MongoGatewayEndToEndScenario() {
    }

    /** The MongoDB behind the gateway, from {@code mongo-it.properties} and its overrides. */
    record Backend(String host, int port, String username, String password, String authSource, boolean tls,
                   boolean tlsAllowInvalidCertificates) {

        private static final String RESOURCE = "mongo-it.properties";
        private static final String PREFIX = "mongo.it.";

        static Backend load() {
            Properties file = new Properties();
            try (InputStream in = MongoGatewayEndToEndScenario.class.getClassLoader().getResourceAsStream(RESOURCE)) {
                if (in != null) {
                    file.load(in);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read " + RESOURCE, e);
            }
            BiFunction<String, String, String> get = (key, defaultValue) -> {
                String name = PREFIX + key;
                String value = System.getProperty(name);
                if (value == null) {
                    value = System.getenv(name.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_'));
                }
                if (value == null) {
                    value = file.getProperty(name, "");
                }
                return value.isBlank() ? defaultValue : value.trim();
            };
            return new Backend(get.apply("host", "localhost"), Integer.parseInt(get.apply("port", "27017")),
                    get.apply("username", ""), get.apply("password", ""), get.apply("auth-source", "admin"),
                    Boolean.parseBoolean(get.apply("tls", "false")),
                    Boolean.parseBoolean(get.apply("tls-allow-invalid-certificates", "false")));
        }

        /** The connection string of a client of this MongoDB, directly. */
        String directConnectionString() {
            List<String> options = new ArrayList<>();
            if (tls) {
                options.add("tls=true");
                if (tlsAllowInvalidCertificates) {
                    options.add("tlsAllowInvalidCertificates=true");
                }
            }
            return connectionString(host, port, options);
        }

        /** The connection string of a client of the gateway, with the credentials the gateway relays to this MongoDB. */
        String gatewayConnectionString(int gatewayPort) {
            return connectionString("localhost", gatewayPort, new ArrayList<>());
        }

        private String connectionString(String toHost, int toPort, List<String> options) {
            String credentials = "";
            if (!username.isEmpty()) {
                credentials = encode(username) + ":" + encode(password) + "@";
                options.add(0, "authSource=" + encode(authSource));
            }
            return "mongodb://" + credentials + toHost + ":" + toPort + "/"
                    + (options.isEmpty() ? "" : "?" + String.join("&", options));
        }

        private static String encode(String value) {
            return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
        }
    }

    /**
     * The profile overrides: the gateway enabled, without TLS, with the transform config of the tests, in front
     * of the MongoDB of {@code mongo-it.properties}.
     */
    static Map<String, String> enable(Map<String, String> props) {
        props.put("proxy.mongo.enabled", "true");
        props.put("proxy.mongo.host", "localhost");
        props.put("proxy.mongo.tls.mode", "disabled");
        props.put("proxy.mongo.transform-config-file", "./src/test/resources/mongo_transform_config.json");
        props.put("proxy.mongo.backend.host", BACKEND.host());
        props.put("proxy.mongo.backend.port", Integer.toString(BACKEND.port()));
        props.put("proxy.mongo.backend.tls", Boolean.toString(BACKEND.tls()));
        props.put("proxy.mongo.backend.tls-allow-invalid-certificates", Boolean.toString(BACKEND.tlsAllowInvalidCertificates()));
        props.put("quarkus.mongodb.connection-string", BACKEND.directConnectionString());
        return props;
    }

    /** Skip when the MongoDB behind the gateway is not reachable. */
    static void assumeReachable(com.mongodb.client.MongoClient direct) {
        try {
            direct.getDatabase("admin").runCommand(new Document("ping", 1));
        } catch (RuntimeException e) {
            Assumptions.abort("The MongoDB behind the gateway (" + BACKEND.host() + ":" + BACKEND.port()
                    + ") is not reachable: " + e.getMessage());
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
                .applyConnectionString(new ConnectionString(BACKEND.gatewayConnectionString(port)))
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
