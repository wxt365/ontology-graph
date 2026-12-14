package org.ontograph.bolt;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class PackStreamTest {
    @Test
    void encode_dorisExactNumbers_preservesDigitsWithoutDoubleRounding() throws Exception {
        var decimal = new java.math.BigDecimal("12345678901234567890.123456789012345678");
        var integer = new java.math.BigInteger("170141183460469231731687303715884105727");
        var values = PackStream.decode(PackStream.encode(0x71, List.of(List.of(decimal, integer, java.math.BigInteger.ONE))));
        assertEquals(List.of(decimal.toString(), integer.toString(), 1L), values.fields().get(0));
    }

    @Test
    void encode_largeResponse_rejectsBeforeGrowingBeyondMessageLimit() {
        assertThrows(IOException.class, () -> PackStream.encode(0x71, List.of("x".repeat(PackStream.MAX_MESSAGE_BYTES))));
    }

    @Test
    void encode_nestedValues_roundTripsNullUnicodeAndIntegerBoundaries() throws Exception {
        var row = new ArrayList<>(Arrays.asList(null, true, false, -17L, -128L, -32769L, 128L,
                32768L, Long.MIN_VALUE, Long.MAX_VALUE, 1.25, "设备中文", "x".repeat(300)));
        var message = PackStream.decode(PackStream.encode(0x10, List.of(row, Map.of("参数", "value"))));
        assertEquals(0x10, message.signature());
        assertEquals(row, message.fields().get(0));
        assertEquals(Map.of("参数", "value"), message.fields().get(1));
    }

    @Test
    void decode_malformedPayloads_rejectsBeforeAllocation() {
        for (byte[] payload : List.of(
                new byte[]{(byte) 0xB1, 0x10, (byte) 0xD2, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
                new byte[]{(byte) 0xB1, 0x10, (byte) 0x81, (byte) 0xFF},
                new byte[]{(byte) 0xB1, 0x10, (byte) 0xA2, (byte) 0x81, 'x', 1, (byte) 0x81, 'x', 2},
                new byte[]{(byte) 0xB0, 0x10, 0},
                new byte[]{(byte) 0x91, 1})) {
            assertThrows(IOException.class, () -> PackStream.decode(payload));
        }
    }

    @Test
    void encode_excessiveNesting_rejectsPayload() {
        Object value = "end";
        for (int i = 0; i < 40; i++) value = List.of(value);
        Object nested = value;
        assertThrows(IOException.class, () -> PackStream.encode(0x10, List.of(nested)));
    }
}
