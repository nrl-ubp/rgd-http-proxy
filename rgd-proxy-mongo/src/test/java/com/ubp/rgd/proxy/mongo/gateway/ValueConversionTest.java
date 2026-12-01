package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.mongo.config.FunctionPhaseConfig;
import com.ubp.rgd.proxy.mongo.config.MongoTransformConfig;
import org.bson.BsonDecimal128;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValueConversionTest {

    @Test
    void aProtectedNumberNeverLosesADigit() {
        assertEquals(new BsonInt32(98213), LeafPlans.toNumber(new BsonInt32(42), "98213"));
        assertEquals(new BsonInt64(9_821_345_678L), LeafPlans.toNumber(new BsonInt32(42), "9821345678"), "widened");
        assertEquals(new BsonDouble(98213.45), LeafPlans.toNumber(new BsonDouble(12345.67), "98213.45"));
        String sequence = "-888123456789012.8888";
        assertEquals(new BsonDecimal128(new Decimal128(new BigDecimal(sequence))), LeafPlans.toNumber(new BsonDouble(1.5), sequence),
                "an RPS sequence token a double cannot hold exactly is kept as a Decimal128");
        assertEquals(new BsonDecimal128(new Decimal128(new BigDecimal(sequence))), LeafPlans.toNumber(new BsonInt32(7), sequence));
        assertEquals(new BsonString("RG{BxAbCdEf-AB}"), LeafPlans.toNumber(new BsonInt32(7), "RG{BxAbCdEf-AB}"));
        String tooLong = "-888" + "1".repeat(40) + ".8888";
        assertEquals(new BsonString(tooLong), LeafPlans.toNumber(new BsonDouble(1.5), tooLong), "more digits than a Decimal128");
    }

    @Test
    void aClearRpsNumberTakesTheNarrowestExactType() {
        assertEquals(new BsonInt32(42), LeafPlans.narrowest("42"));
        assertEquals(new BsonInt64(4_200_000_000L), LeafPlans.narrowest("4200000000"));
        assertEquals(new BsonDouble(12345.67), LeafPlans.narrowest("12345.67"));
        assertEquals(new BsonDouble(3.0), LeafPlans.narrowest("3.0"), "a value written with a fraction stays a double");
        assertEquals(new BsonDecimal128(new Decimal128(new BigDecimal("0.1000000000000000000001"))),
                LeafPlans.narrowest("0.1000000000000000000001"));
        assertEquals(new BsonString("n/a"), LeafPlans.narrowest("n/a"));
    }

    @Test
    void secretsManagerLabelsAreResolvedAtStartup() {
        Rules rules = TestSupport.personsRules("wdx1.persons");
        assertEquals(TestSupport.CH, rules.find("wdx1", "persons").secretsManager);
        assertEquals(TestSupport.LU, rules.functionSecretsManager(""), "the default of the mapping file");
        assertEquals(TestSupport.CH, rules.functionSecretsManager("ch"), "labels are case-insensitive");
        assertThrows(IllegalArgumentException.class, () -> rules.functionSecretsManager("XX"));

        MongoTransformConfig config = TestSupport.personsConfig("wdx1.persons");
        config.getCollections().get(0).setSecretsManager("XX");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new Rules(config, TestSupport::secretsManager));
        assertTrue(error.getMessage().contains("secrets-manager of the collections [wdx1.persons]"), error.getMessage());

        MongoTransformConfig function = TestSupport.personsConfig("wdx1.persons");
        FunctionPhaseConfig phase = new FunctionPhaseConfig();
        phase.setSecretsManager("CH");
        function.setTransformFunction(phase);
        assertEquals(TestSupport.CH, new Rules(function, TestSupport::secretsManager).functionSecretsManager(null));
        assertNull(new Rules(function).functionSecretsManager(null), "without mapping file, the engine's default");
    }
}
