package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.fpe.FPEEndPointTransformer;
import com.ubp.rgd.proxy.mongo.config.CollectionTransformConfig;
import com.ubp.rgd.proxy.mongo.config.MongoTransformConfig;
import com.ubp.rgd.proxy.sqlgateway.TlsMaterialLoader;
import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import com.ubp.rgd.proxy.transform.config.EntityTransformConfig;
import com.ubp.rgd.proxy.transform.model.Evidence;
import com.ubp.rgd.proxy.transform.model.MappedValue;
import com.ubp.rgd.proxy.transform.model.ProcessingContext;
import com.ubp.rgd.proxy.transform.model.RightContext;
import com.ubp.rgd.proxy.transform.model.ValueKind;
import com.ubp.rgd.proxy.transform.model.ValueMapping;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The FPE transformer, the configuration and the certificates of the tests. */
final class TestSupport {

    static final FPEEndPointTransformer FPE = FPEEndPointTransformer.withKey("000102030405060708090A0B0C0D0E0F");

    /** The secrets manager mapping of the tests, as {@code secrets_manager_mapping.json}: CH, LU, LU by default. */
    static final UUID CH = UUID.fromString("479d4a15-1412-4fc1-9498-efee9dc4af3a");
    static final UUID LU = UUID.fromString("f234b749-1415-4c94-ac91-accf9f6ce5d2");

    static UUID secretsManager(String label) {
        if (label == null || label.isBlank()) {
            return LU;
        }
        return switch (label.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "CH" -> CH;
            case "LU" -> LU;
            default -> throw new IllegalArgumentException("Unknown secrets manager label '" + label + "'");
        };
    }

    /** The persons rules, protecting with the CH secrets manager. */
    static Rules personsRules(String... namespaces) {
        return new Rules(personsConfig(namespaces), TestSupport::secretsManager);
    }

    private TestSupport() {
    }

    static String protect(String clear, String className, String propertyName, ValueKind kind) throws Exception {
        MappedValue value = new MappedValue(new ValueMapping(className, propertyName), clear, kind);
        ProcessingContext context = new ProcessingContext();
        context.addEvidence(new Evidence("Action", "Protect"));
        FPE.transformData(new MappedValue[]{value}, new RightContext(), context);
        return value.getTransformed();
    }

    static EntityTransformConfig path(String jsonPath, String property) {
        EntityTransformConfig config = new EntityTransformConfig();
        config.setJsonPath(jsonPath);
        config.setRpsClassName("Person");
        config.setRpsPropertyName(property);
        return config;
    }

    static PhaseConfig phase(String action) {
        PhaseConfig phase = new PhaseConfig();
        phase.setRightContextEvidences(new HashMap<>(Map.of("Target", "WDX1", "Module", "MongoGateway")));
        phase.setProcessingContextEvidences(new HashMap<>(Map.of("Action", action)));
        return phase;
    }

    /** The persons collections: names, birth date, salary, age, cities of the addresses, tags. */
    static MongoTransformConfig personsConfig(String... namespaces) {
        CollectionTransformConfig persons = new CollectionTransformConfig();
        persons.setCollections(List.of(namespaces));
        persons.setSecretsManager("CH");
        persons.setBefore(phase("Protect"));
        persons.setAfter(phase("Unprotect"));
        persons.setEntityTransformConfigs(List.of(
                path("$.lastName", "LastName"),
                path("$.firstName", "FirstName"),
                path("$.birthDate", "BirthDate"),
                path("$.salary", "Salary"),
                path("$.age", "Age"),
                path("$.addresses[*].city", "City"),
                path("$.tags", "Tag"),
                path("$.email", "Email"),
                path("$.notes", "Notes")));
        MongoTransformConfig config = new MongoTransformConfig();
        config.setCollections(List.of(persons));
        return config;
    }

    static RequestTransformer requests(Rules rules) {
        return new RequestTransformer(FPE, () -> rules);
    }

    static ReplyTransformer replies(Rules rules) {
        return new ReplyTransformer(FPE, () -> rules);
    }

    /** A self-signed certificate for localhost: the server TLS context, and a client one trusting it. */
    record Certificate(SSLContext server, SSLContext client) {

        static Certificate generate(Path directory) throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            X500Name subject = new X500Name("CN=localhost,O=UBP Test");
            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(System.nanoTime()),
                    Date.from(Instant.now().minus(Duration.ofDays(1))), Date.from(Instant.now().plus(Duration.ofDays(30))),
                    subject, keyPair.getPublic());
            builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[]{
                    new GeneralName(GeneralName.dNSName, "localhost"), new GeneralName(GeneralName.iPAddress, "127.0.0.1")}));
            X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
                    builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate())));
            Path chain = Files.writeString(directory.resolve("chain.pem"), pem("CERTIFICATE", certificate.getEncoded()));
            Path key = Files.writeString(directory.resolve("key.pem"), pem("PRIVATE KEY", keyPair.getPrivate().getEncoded()));
            SSLContext server = TlsMaterialLoader.load(new TlsMaterialLoader.Settings(Optional.empty(), Optional.empty(),
                    Optional.empty(), Optional.of(chain.toString()), Optional.of(key.toString())),
                    new TlsMaterialLoader.Feature("MongoDB gateway", "proxy.mongo.tls.")).sslContext();
            KeyStore trust = KeyStore.getInstance("PKCS12");
            trust.load(null, null);
            trust.setCertificateEntry("gateway", certificate);
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trust);
            SSLContext client = SSLContext.getInstance("TLS");
            client.init(null, factory.getTrustManagers(), null);
            return new Certificate(server, client);
        }

        private static String pem(String type, byte[] der) {
            return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                    .encodeToString(der) + "\n-----END " + type + "-----\n";
        }
    }
}
