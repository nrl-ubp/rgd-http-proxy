package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.transform.EndPointTransformer;
import org.bson.types.Decimal128;

/** The real-server suite with the FPE transformer: every BSON type is kept. */
class FpeRealServerTest extends MongoGatewayRealServerTest {

    @Override
    EndPointTransformer transformer() {
        return TestSupport.FPE;
    }

    @Override
    Class<?> storedNumberType(Class<?> clearType) {
        return clearType;
    }

    @Override
    Class<?> readDecimalType() {
        return Decimal128.class;
    }
}
