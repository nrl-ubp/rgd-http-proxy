package com.ubp.rgd.proxy.rps;

import com.ubp.rgd.proxy.transform.model.RightContext;
import com.ubp.rgd.proxy.transform.model.Evidence;
import com.ubp.rgd.proxy.transform.model.ProcessingContext;
import com.ubp.rgd.proxy.transform.model.ValueMapping;
import com.ubp.rgd.proxy.transform.model.MappedValue;
import com.ubp.rgd.proxy.transform.TransformException;
import com.ubp.rgd.proxy.transform.ValuePlan;
import com.ubp.rgd.proxy.transform.config.EndPointTransformConfig;
import com.ubp.rgd.proxy.transform.config.EntityTransformConfig;
import jakarta.ws.rs.core.MultivaluedHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Checks that {@link RPSEndPointTransformer} unprotects the values of an unknown secrets manager with
 * the one that created each token, in one engine call per secrets manager.
 */
class RPSEndPointTransformerTokenSecretsManagerTest {

    private static final UUID CH = UUID.fromString("16ec8462-e8d5-4a2c-b8df-f253e09bd274");
    private static final UUID LU = UUID.fromString("b9f72aef-6c1b-4556-bf65-9813f122cf8b");

    private static final String CH_TOKEN_1 = "RG{BxAbCd1234Aaa}";
    private static final String CH_TOKEN_2 = "RG{BxAbCd1234Bbb}";
    private static final String LU_TOKEN = "RG{CxEfGh5678Ccc}";

    /** One recorded engine call. */
    private record EngineCall(List<String> values, UUID secretsManager) {
    }

    private final List<EngineCall> calls = new ArrayList<>();
    private TokenSecretsManagerResolver resolver;
    private RPSEndPointTransformer transformer;

    @BeforeEach
    void setUp() {
        resolver = mock(TokenSecretsManagerResolver.class);

        when(resolver.secretsManagerIdResolve(CH_TOKEN_1, "Person", "ShortString")).thenReturn(CH);
        when(resolver.secretsManagerIdResolve(CH_TOKEN_2, "Person", "ShortString")).thenReturn(CH);
        when(resolver.secretsManagerIdResolve(LU_TOKEN, "Person", "ShortString")).thenReturn(LU);

        transformer = new RPSEndPointTransformer() {
            @Override
            protected void callEngine(MappedValue[] values, RightContext rightContext,
                                      ProcessingContext processingContext, UUID secretsManager) {
                calls.add(new EngineCall(Arrays.stream(values).map(MappedValue::getOriginal).toList(), secretsManager));
            }
        };
        transformer.tokenSecretsManagerResolver = resolver;
    }

    @Test
    @DisplayName("Tokens of two secrets managers are unprotected in one call per secrets manager")
    void groupsBySecretsManager() throws Exception {
        transformer.transformData(values(CH_TOKEN_1, LU_TOKEN, CH_TOKEN_2), new RightContext(), action("Unprotect"), null);

        assertEquals(List.of(
                new EngineCall(List.of(CH_TOKEN_1, CH_TOKEN_2), CH),
                new EngineCall(List.of(LU_TOKEN), LU)), calls);
    }

    @Test
    @DisplayName("A token repeated in the call is resolved each time, the resolver cache saves the lookups")
    void repeatedTokenIsResolvedThroughTheCache() throws Exception {
        transformer.transformData(values(CH_TOKEN_1, CH_TOKEN_1, CH_TOKEN_1), new RightContext(), action("unprotect"), null);

        verify(resolver, times(3)).secretsManagerIdResolve(CH_TOKEN_1, "Person", "ShortString");
        assertEquals(List.of(new EngineCall(List.of(CH_TOKEN_1, CH_TOKEN_1, CH_TOKEN_1), CH)), calls);
    }

    @Test
    @DisplayName("An explicit secrets manager is used as is, without resolving the tokens")
    void explicitSecretsManagerWins() throws Exception {
        transformer.transformData(values(CH_TOKEN_1, LU_TOKEN), new RightContext(), action("Unprotect"), LU);

        verifyNoInteractions(resolver);
        assertEquals(List.of(new EngineCall(List.of(CH_TOKEN_1, LU_TOKEN), LU)), calls);
    }

    @Test
    @DisplayName("Protecting never resolves a secrets manager")
    void protectIsUnchanged() throws Exception {
        transformer.transformData(values("John", CH_TOKEN_1), new RightContext(), action("Protect"), null);

        verifyNoInteractions(resolver);
        assertEquals(List.of(new EngineCall(List.of("John", CH_TOKEN_1), null)), calls);
    }

    @Test
    @DisplayName("Blank values are preserved while nonblank values are sent to the engine")
    void protectSkipsBlankValues() throws Exception {
        MappedValue[] input = values("", "John", " \t ");

        transformer.transformData(input, new RightContext(), action("Protect"), CH);

        assertEquals("", input[0].getTransformed());
        assertEquals(" \t ", input[2].getTransformed());
        assertEquals(List.of(new EngineCall(List.of("John"), CH)), calls);
        verifyNoInteractions(resolver);
    }

    @Test
    @DisplayName("An all-blank batch does not call the engine or resolve secrets managers")
    void allBlankValuesSkipEngineForProtectAndUnprotect() throws Exception {
        for (String action : List.of("Protect", "Unprotect")) {
            MappedValue[] input = values("", " \t ");

            transformer.transformData(input, new RightContext(), action(action), null);

            assertEquals("", input[0].getTransformed());
            assertEquals(" \t ", input[1].getTransformed());
        }
        assertTrue(calls.isEmpty());
        verifyNoInteractions(resolver);
    }

    @Test
    @DisplayName("An engine error on a nonblank value is not hidden")
    void nonBlankEngineErrorIsPreserved() throws Exception {
        RPSEndPointTransformer failingTransformer = new RPSEndPointTransformer() {
            @Override
            protected void callEngine(MappedValue[] values, RightContext rightContext,
                                      ProcessingContext processingContext, UUID secretsManager) {
                values[0].setError("Invalid data format");
            }
        };
        ValuePlan plan = ValuePlan.of(new ValueMapping("Person", "ShortString"), "John", null);
        MappedValue blank = values("")[0];

        failingTransformer.transformData(new MappedValue[]{blank, plan.rpsValues().getFirst()},
                new RightContext(), action("Protect"), null);

        assertEquals("", blank.getTransformed());
        assertThrows(TransformException.class, plan::reassemble);
    }

    @Test
    @DisplayName("A JSON request preserves blank and null fields while protecting nonblank fields")
    void jsonRequestPreservesBlankAndNullFields() throws Exception {
        RPSEndPointTransformer jsonTransformer = new RPSEndPointTransformer() {
            @Override
            protected void callEngine(MappedValue[] values, RightContext rightContext,
                                      ProcessingContext processingContext, UUID secretsManager) {
                calls.add(new EngineCall(Arrays.stream(values).map(MappedValue::getOriginal).toList(), secretsManager));
                for (MappedValue value : values) {
                    value.setTransformed("TOK_" + value.getOriginal());
                }
            }
        };
        EntityTransformConfig empty = entity("$.empty");
        EntityTransformConfig spaces = entity("$.spaces");
        EntityTransformConfig missing = entity("$.missing");
        EntityTransformConfig name = entity("$.name");
        EndPointTransformConfig config = new EndPointTransformConfig();
        config.setEndpointTransformWhen("BEFORE");
        config.setEntityTransformConfigs(Set.of(empty, spaces, missing, name));

        String result = jsonTransformer.transform(
                "{\"empty\":\"\",\"spaces\":\"  \",\"missing\":null,\"name\":\"John\"}",
                new MultivaluedHashMap<>(), new MultivaluedHashMap<>(), config, CH);

        assertEquals("{\"empty\":\"\",\"spaces\":\"  \",\"missing\":null,\"name\":\"TOK_John\"}", result);
        assertEquals(List.of(new EngineCall(List.of("John"), CH)), calls);
    }

    @Test
    @DisplayName("A token that cannot be resolved fails the call before any engine call")
    void unresolvedTokenFailsUpFront() {
        String unknown = "RG{DxIjKl9012Ddd}";
        when(resolver.secretsManagerIdResolve(unknown, "Person", "ShortString")).thenThrow(new SecretsManagerNotFoundException("not found"));

        assertThrows(SecretsManagerNotFoundException.class, () ->
                transformer.transformData(values(CH_TOKEN_1, unknown), new RightContext(), action("Unprotect"), null));

        assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("Values that are not tokens go along with the first secrets manager")
    void nonTokensJoinTheFirstGroup() throws Exception {
        MappedValue[] input = values("plain", LU_TOKEN, "", CH_TOKEN_1);
        transformer.transformData(input, new RightContext(), action("Unprotect"), null);

        assertEquals(List.of(
            new EngineCall(List.of(LU_TOKEN, "plain"), LU),
                new EngineCall(List.of(CH_TOKEN_1), CH)), calls);
        assertEquals("", input[2].getTransformed());
    }

    @Test
    @DisplayName("Without any token, a single call is made with the default secrets manager")
    void noTokenAtAll() throws Exception {
        transformer.transformData(values("plain", "", "RG{}"), new RightContext(), action("Unprotect"), null);

        verifyNoInteractions(resolver);
        assertEquals(1, calls.size());
        assertNull(calls.getFirst().secretsManager());
        assertEquals(List.of("plain", "RG{}"), calls.getFirst().values());
    }

    @Test
    @DisplayName("Every token format is resolved, not only the RG{...} tokens")
    void resolvesEveryTokenFormat() throws Exception {
        List<String> tokens = List.of("RPSDOC+payload+RPSDOC", "-888123456.8888", "RG{abc}@example.com", "1985-03-12", "RG{BxCDEF-AB}");
        for (String token : tokens) {
            when(resolver.secretsManagerIdResolve(token, "Person", "ShortString")).thenReturn(CH);
        }
        List<String> all = new ArrayList<>(tokens);
        all.add("John");

        transformer.transformData(values(all.toArray(String[]::new)), new RightContext(), action("Unprotect"), null);

        for (String token : tokens) {
            verify(resolver).secretsManagerIdResolve(token, "Person", "ShortString");
        }
        verify(resolver, times(tokens.size())).secretsManagerIdResolve(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        assertEquals(List.of(new EngineCall(all, CH)), calls);
    }

    private static MappedValue[] values(String... originals) {
        return Arrays.stream(originals)
                .map(value -> new MappedValue(new ValueMapping("Person", "ShortString"), value))
                .toArray(MappedValue[]::new);
    }

    private static EntityTransformConfig entity(String jsonPath) {
        EntityTransformConfig config = new EntityTransformConfig();
        config.setJsonPath(jsonPath);
        config.setRpsClassName("Person");
        config.setRpsPropertyName("ShortString");
        return config;
    }

    private static ProcessingContext action(String action) {
        ProcessingContext context = new ProcessingContext();
        context.addEvidence(new Evidence("Action", action));
        return context;
    }
}
