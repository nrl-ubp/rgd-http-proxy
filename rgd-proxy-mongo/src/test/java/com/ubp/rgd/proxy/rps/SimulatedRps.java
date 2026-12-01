package com.ubp.rgd.proxy.rps;

import com.ubp.rgd.proxy.transform.model.Evidence;
import com.ubp.rgd.proxy.transform.model.MappedValue;
import com.ubp.rgd.proxy.transform.model.ProcessingContext;
import com.ubp.rgd.proxy.transform.model.RightContext;
import org.bson.BsonBinary;
import org.bson.BsonDocument;
import org.bson.UuidRepresentation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The real {@link RPSEndPointTransformer} and {@link TokenSecretsManagerResolver} in front of a simulated
 * RegData engine, for the tests that cannot reach the engine.
 * <p>
 * The engine writes the real RPS token formats, deterministic per secrets manager and property:
 * <ul>
 *     <li>{@code *Email}: {@code RG{...}@example.com};</li>
 *     <li>{@code *Date}: another {@code yyyy-MM-dd} date;</li>
 *     <li>{@code Salary}, {@code Age}, {@code *Number}: a sequence token {@code -888<digits>.8888};</li>
 *     <li>{@code Notes}: a document {@code RPSDOC+...+RPSDOC};</li>
 *     <li>any other property: a short token {@code RG{Bx<10 characters>-AB}}.</li>
 * </ul>
 * Unprotecting a token with another secrets manager than the one that created it fails, as the engine
 * would; a value that is not a token is handed back unchanged. Only the database lookups of the resolver
 * are simulated: the token formats are told apart by its real code, so a token cut or altered by the
 * gateway fails to resolve as it would in production.
 */
public final class SimulatedRps {

    /** What the engine is asked: the action, the secrets manager and the values. */
    public record Call(String action, UUID secretsManager, List<String> values) {
    }

    /** The secrets manager of a protect call without any. */
    public static final UUID ENGINE_DEFAULT = UUID.fromString("00000000-0000-4000-8000-000000000001");

    public final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Map<String, Origin> tokens = new ConcurrentHashMap<>();
    private final Map<String, UUID> secretsManagerByVersion = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> versionBySecretsManager = new ConcurrentHashMap<>();
    private final RPSEndPointTransformer transformer;

    private record Origin(UUID secretsManager, String clear) {
    }

    public SimulatedRps() {
        TokenSecretsManagerResolver resolver = new TokenSecretsManagerResolver() {
            @Override
            protected RPSConfigProperty findProperty(String propertyClassName, String propertyName) {
                RPSConfigProperty property = new RPSConfigProperty();
                property.id = UUID.nameUUIDFromBytes((propertyClassName + "." + propertyName).getBytes(StandardCharsets.UTF_8)).toString();
                property.className = propertyClassName;
                property.propertyName = propertyName;
                property.configurationId = UUID.nameUUIDFromBytes("configuration".getBytes(StandardCharsets.UTF_8)).toString();
                return property;
            }

            @Override
            protected Optional<BsonDocument> lookupInMongoDb(String token, RPSConfigProperty configProperty) {
                TokenKind kind = kindOf(token).filter(k -> k != TokenKind.RG_OTHER).orElseThrow(() ->
                        new SecretsManagerNotFoundException("Unsupported token format: " + token));
                if (kind == TokenKind.SHIFTED_OPE && getIndexFromLabel(token.substring(3, token.length() - 1)) < 0) {
                    throw new SecretsManagerNotFoundException("Unsupported token format: " + token);
                }
                Origin origin = tokens.get(token);
                if (origin == null) {
                    return Optional.empty();
                }
                UUID version = versionBySecretsManager.computeIfAbsent(origin.secretsManager(), this::register);
                return Optional.of(new BsonDocument("SecretVersionId", new BsonBinary(version, UuidRepresentation.C_SHARP_LEGACY)));
            }

            private UUID register(UUID secretsManager) {
                UUID version = UUID.randomUUID();
                String key = legacyCSharpBinaryToUuid(new BsonBinary(version, UuidRepresentation.C_SHARP_LEGACY).getData());
                secretsManagerByVersion.put(key, secretsManager);
                return version;
            }

            @Override
            protected Optional<UUID> lookupInSqlServer(String token, String secretVersionId) {
                return Optional.ofNullable(secretsManagerByVersion.get(secretVersionId));
            }
        };
        transformer = new RPSEndPointTransformer() {
            @Override
            protected void callEngine(MappedValue[] values, RightContext rightContext, ProcessingContext processingContext,
                                      UUID secretsManager) {
                engine(values, processingContext, secretsManager);
            }
        };
        transformer.tokenSecretsManagerResolver = resolver;
    }

    public RPSEndPointTransformer transformer() {
        return transformer;
    }

    /** @return the secrets manager that created a token, {@code null} when it is none of the engine's tokens */
    public UUID secretsManagerOf(String token) {
        Origin origin = tokens.get(token);
        return origin == null ? null : origin.secretsManager();
    }

    private void engine(MappedValue[] values, ProcessingContext context, UUID secretsManager) {
        String action = context.getEvidences().stream().filter(e -> "Action".equalsIgnoreCase(e.getName()))
                .map(Evidence::getValue).findFirst().orElse("Protect");
        calls.add(new Call(action, secretsManager, java.util.Arrays.stream(values).map(MappedValue::getOriginal).toList()));
        boolean unprotect = "Unprotect".equalsIgnoreCase(action);
        UUID used = secretsManager == null ? ENGINE_DEFAULT : secretsManager;
        for (MappedValue value : values) {
            String original = value.getOriginal();
            if (!unprotect) {
                String token = token(used, value.getMapping().getPropertyName(), original);
                tokens.putIfAbsent(token, new Origin(used, original));
                value.setTransformed(token);
                continue;
            }
            Origin origin = tokens.get(original);
            if (origin == null) {
                value.setTransformed(original);
            } else if (!origin.secretsManager().equals(used)) {
                value.setError("The token was not created with the secrets manager " + used);
            } else {
                value.setTransformed(origin.clear());
            }
        }
    }

    private static String token(UUID secretsManager, String property, String value) {
        byte[] hash = sha256(secretsManager + "|" + property + "|" + value);
        String lower = property.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith("email")) {
            return "RG{" + alphanumeric(hash, 12) + "}@example.com";
        }
        if (lower.endsWith("date")) {
            return LocalDate.of(2000, 1, 1).plusDays(Math.floorMod(java.nio.ByteBuffer.wrap(hash).getInt(), 36_500)).toString();
        }
        if (lower.equals("salary") || lower.equals("age") || lower.endsWith("number")) {
            long digits = Math.floorMod(java.nio.ByteBuffer.wrap(hash).getLong(), 1_000_000_000_000L);
            return "-888" + digits + ".8888";
        }
        if (lower.equals("notes")) {
            return "RPSDOC+" + Base64.getEncoder().encodeToString(hash) + "+RPSDOC";
        }
        return "RG{Bx" + alphanumeric(hash, 10) + "-AB}";
    }

    private static String alphanumeric(byte[] hash, int length) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder text = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            text.append(alphabet.charAt((hash[i] & 0xFF) % alphabet.length()));
        }
        return text.toString();
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
