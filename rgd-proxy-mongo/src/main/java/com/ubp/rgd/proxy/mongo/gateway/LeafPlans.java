package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.transform.DateValues;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import com.ubp.rgd.proxy.transform.ValuePlan;
import com.ubp.rgd.proxy.transform.config.EntityTransformConfig;
import com.ubp.rgd.proxy.transform.model.MappedValue;
import com.ubp.rgd.proxy.transform.model.ValueKind;
import com.ubp.rgd.proxy.transform.model.ValueMapping;
import org.bson.BsonDateTime;
import org.bson.BsonDecimal128;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.bson.types.Decimal128;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * How a single BSON value is transformed, the way the HTTP proxy transforms a JSON value: a text is
 * split by the {@code extract-regex} (protect) or the token pattern (unprotect), a number and a date
 * are transformed as a whole.
 * <p>
 * Only the date part of a date is transformed, its time of day kept: a protected date that is still a
 * date (FPE, RPS date properties) stays a BSON date. A protected number keeps its BSON type when it is
 * exact there, else it becomes an exact {@code Decimal128} (an RPS number token), else a string (an
 * {@code RG{...}} token). RPS gives the clear numbers back in the narrowest exact type.
 */
final class LeafPlans {

    private static final Logger LOG = LoggerFactory.getLogger(LeafPlans.class);
    private static final Pattern DATE_PATTERN = Pattern.compile(EntityTransformConfig.DATE_REGEXP);
    private static final long MILLIS_PER_DAY = 86_400_000L;

    private LeafPlans() {
    }

    /**
     * @param value  the value found at a configured path
     * @param writer replaces the value in its document
     * @return the slot, or {@code null} when the value holds nothing to transform
     */
    static TransformBatch.Slot plan(BsonValue value, EntityTransformConfig config, String action,
                                    EndPointTransformer transformer, Consumer<BsonValue> writer) throws TransformException {
        ValueMapping mapping = new ValueMapping(config.getRpsClassName(), config.getRpsPropertyName());
        boolean preservesTypes = transformer.preservesValueTypes();
        // RPS gives the clear numbers back as text: they take the narrowest exact type again.
        boolean restoreNumbers = !preservesTypes && UNPROTECT.equalsIgnoreCase(action);
        return switch (value.getBsonType()) {
            case STRING -> text(value.asString().getValue(), mapping, config, action, transformer, writer);
            case INT32, INT64, DOUBLE, DECIMAL128 -> number(value, mapping, restoreNumbers, writer);
            case DATE_TIME -> date(value.asDateTime(), mapping, writer);
            default -> null;
        };
    }

    private static final String UNPROTECT = "Unprotect";

    /**
     * A text. With a transformer whose tokens are not all {@code RG{...}} words (RPS: documents, numbers,
     * e-mails, dates), a value protected whole, i.e. without {@code extract-regex}, is unprotected whole: the
     * engine hands back unchanged what is not one of its tokens.
     */
    private static TransformBatch.Slot text(String text, ValueMapping mapping, EntityTransformConfig config, String action,
                                            EndPointTransformer transformer, Consumer<BsonValue> writer)
            throws TransformException {
        boolean preservesTypes = transformer.preservesValueTypes();
        boolean isDate = preservesTypes ? DateValues.isDate(text) : DATE_PATTERN.matcher(text).find();
        boolean whole = !preservesTypes && UNPROTECT.equalsIgnoreCase(action)
                && (config.getExtractRegex() == null || config.getExtractRegex().isEmpty());
        Pattern pattern = whole ? null
                : isDate ? (preservesTypes ? null : DATE_PATTERN)
                : ValuePlan.extractionPattern(action, config.getExtractRegex(), preservesTypes ? transformer.tokenPattern() : null);
        if (whole && text.isEmpty()) {
            return null;
        }
        ValuePlan plan = ValuePlan.of(mapping, text, pattern, isDate ? ValueKind.DATE : ValueKind.TEXT);
        if (plan.rpsValues().isEmpty()) {
            return null;
        }
        return new TransformBatch.Slot() {
            @Override
            public List<MappedValue> values() {
                return plan.rpsValues();
            }

            @Override
            public void apply() throws TransformException {
                String transformed = plan.reassemble();
                if (!transformed.equals(text)) {
                    writer.accept(new BsonString(transformed));
                }
            }
        };
    }

    private static TransformBatch.Slot number(BsonValue value, ValueMapping mapping, boolean restore,
                                              Consumer<BsonValue> writer) {
        String text = switch (value.getBsonType()) {
            case INT32 -> Integer.toString(value.asInt32().getValue());
            case INT64 -> Long.toString(value.asInt64().getValue());
            case DOUBLE -> BigDecimal.valueOf(value.asDouble().getValue()).toPlainString();
            default -> value.asDecimal128().getValue().bigDecimalValue().toPlainString();
        };
        MappedValue mapped = new MappedValue(mapping, text, ValueKind.NUMBER);
        return new TransformBatch.Slot() {
            @Override
            public List<MappedValue> values() {
                return List.of(mapped);
            }

            @Override
            public void apply() throws TransformException {
                String transformed = required(mapped);
                if (!transformed.equals(text)) {
                    writer.accept(restore ? narrowest(transformed) : toNumber(value, transformed));
                }
            }
        };
    }

    /**
     * A transformed number in the type of the original one when it is exact there, else an exact
     * {@code Decimal128}, else, when it is no number at all (an {@code RG{...}} token), a string. A token never
     * loses a digit: it could not be unprotected anymore.
     */
    static BsonValue toNumber(BsonValue original, String text) {
        BigDecimal number = parse(text);
        if (number == null) {
            LOG.debug("Transformed value of a {} is not a number, written as a string", original.getBsonType());
            return new BsonString(text);
        }
        switch (original.getBsonType()) {
            case INT32, INT64 -> {
                if (number.scale() <= 0 || number.stripTrailingZeros().scale() <= 0) {
                    BigInteger integer = number.toBigIntegerExact();
                    if (original.isInt32() && integer.bitLength() < 32) {
                        return new BsonInt32(integer.intValue());
                    }
                    if (integer.bitLength() < 64) {
                        return new BsonInt64(integer.longValue());
                    }
                }
            }
            case DOUBLE -> {
                BsonValue exact = exactDouble(number);
                if (exact != null) {
                    return exact;
                }
            }
            default -> {
                // Decimal128 below.
            }
        }
        return decimal(number, text);
    }

    /**
     * A clear number given back as text, in the narrowest type holding it exactly: int32, int64, double (for a
     * value written with a fraction), else {@code Decimal128}.
     */
    static BsonValue narrowest(String text) {
        BigDecimal number = parse(text);
        if (number == null) {
            return new BsonString(text);
        }
        if (number.scale() <= 0) {
            BigInteger integer = number.toBigIntegerExact();
            if (integer.bitLength() < 32) {
                return new BsonInt32(integer.intValue());
            }
            if (integer.bitLength() < 64) {
                return new BsonInt64(integer.longValue());
            }
        } else {
            BsonValue exact = exactDouble(number);
            if (exact != null) {
                return exact;
            }
        }
        return decimal(number, text);
    }

    private static BigDecimal parse(String text) {
        try {
            return new BigDecimal(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BsonValue exactDouble(BigDecimal number) {
        double value = number.doubleValue();
        if (Double.isFinite(value) && new BigDecimal(Double.toString(value)).compareTo(number) == 0) {
            return new BsonDouble(value);
        }
        return null;
    }

    private static BsonValue decimal(BigDecimal number, String text) {
        try {
            return new BsonDecimal128(new Decimal128(number));
        } catch (NumberFormatException | ArithmeticException e) {
            LOG.debug("Transformed number of {} digits does not fit a Decimal128, written as a string", number.precision());
            return new BsonString(text);
        }
    }

    /**
     * A date: its date part is transformed, its time of day kept. A date protected as a date (FPE, and the RPS
     * date properties) stays a BSON date; any other result (an {@code RG{...}} token) becomes a string.
     */
    private static TransformBatch.Slot date(BsonDateTime value, ValueMapping mapping, Consumer<BsonValue> writer) {
        long millis = value.getValue();
        long timeOfDay = Math.floorMod(millis, MILLIS_PER_DAY);
        String text = LocalDate.ofEpochDay(Math.floorDiv(millis, MILLIS_PER_DAY)).toString();
        MappedValue mapped = new MappedValue(mapping, text, ValueKind.DATE);
        return new TransformBatch.Slot() {
            @Override
            public List<MappedValue> values() {
                return List.of(mapped);
            }

            @Override
            public void apply() throws TransformException {
                String transformed = required(mapped);
                if (transformed.equals(text)) {
                    return;
                }
                try {
                    writer.accept(new BsonDateTime(LocalDate.parse(transformed).toEpochDay() * MILLIS_PER_DAY + timeOfDay));
                } catch (RuntimeException e) {
                    LOG.debug("Transformed value of a date is not a yyyy-mm-dd date, written as a string");
                    writer.accept(new BsonString(transformed));
                }
            }
        };
    }

    private static String required(MappedValue value) throws TransformException {
        if (value.getTransformed() == null) {
            throw new TransformException("Transformation did not return a value for a "
                    + value.getMapping().getClassName() + "." + value.getMapping().getPropertyName() + " value"
                    + (value.getError() != null ? ": " + value.getError() : ""));
        }
        return value.getTransformed();
    }
}
