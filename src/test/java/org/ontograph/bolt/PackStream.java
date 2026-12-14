package org.ontograph.bolt;

import java.io.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 仅供测试构造原始协议字节和畸形消息，不进入服务运行产物。
 */
final class PackStream {
    static final int MAX_MESSAGE_BYTES = 1024 * 1024;
    private static final int MAX_DEPTH = 32;

    record Structure(int signature, List<Object> fields) {
    }

    static Structure decode(byte[] message) throws IOException {
        var input = new DataInputStream(new ByteArrayInputStream(message));
        Object value = read(input, 0);
        if (!(value instanceof Structure structure) || input.available() != 0)
            throw new IOException("Bolt 消息必须恰好包含一个结构");
        return structure;
    }

    static byte[] encode(int signature, List<Object> fields) throws IOException {
        if (fields.size() > 15) throw new IOException("Bolt 结构字段超过上限");
        var buffer = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(new FilterOutputStream(buffer) {
            private int size;

            private void reserve(int length) throws IOException {
                if (length > MAX_MESSAGE_BYTES - size) throw new IOException("Bolt 响应消息超过 1 MiB");
                size += length;
            }

            @Override
            public void write(int value) throws IOException {
                reserve(1);
                out.write(value);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                reserve(length);
                out.write(bytes, offset, length);
            }
        })) {
            output.writeByte(0xB0 | fields.size());
            output.writeByte(signature);
            for (Object value : fields) write(output, value, 0);
        }
        return buffer.toByteArray();
    }

    private static Object read(DataInputStream input, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("PackStream 嵌套超过上限");
        int marker = input.readUnsignedByte();
        if (marker <= 0x7F || marker >= 0xF0) return (long) (byte) marker;
        int high = marker & 0xF0;
        int low = marker & 0x0F;
        if (high == 0x80) return string(input, low);
        if (high == 0x90) return list(input, low, depth);
        if (high == 0xA0) return map(input, low, depth);
        if (high == 0xB0) return new Structure(input.readUnsignedByte(), list(input, low, depth));
        return switch (marker) {
            case 0xC0 -> null;
            case 0xC1 -> input.readDouble();
            case 0xC2 -> false;
            case 0xC3 -> true;
            case 0xC8 -> (long) input.readByte();
            case 0xC9 -> (long) input.readShort();
            case 0xCA -> (long) input.readInt();
            case 0xCB -> input.readLong();
            case 0xCC -> bytes(input, input.readUnsignedByte());
            case 0xCD -> bytes(input, input.readUnsignedShort());
            case 0xCE -> bytes(input, input.readInt());
            case 0xD0 -> string(input, input.readUnsignedByte());
            case 0xD1 -> string(input, input.readUnsignedShort());
            case 0xD2 -> string(input, input.readInt());
            case 0xD4 -> list(input, input.readUnsignedByte(), depth);
            case 0xD5 -> list(input, input.readUnsignedShort(), depth);
            case 0xD6 -> list(input, input.readInt(), depth);
            case 0xD8 -> map(input, input.readUnsignedByte(), depth);
            case 0xD9 -> map(input, input.readUnsignedShort(), depth);
            case 0xDA -> map(input, input.readInt(), depth);
            default -> throw new IOException("不支持的 PackStream 标记");
        };
    }

    private static byte[] bytes(DataInputStream input, int length) throws IOException {
        checkLength(input, length);
        byte[] data = new byte[length];
        input.readFully(data);
        return data;
    }

    private static String string(DataInputStream input, int length) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes(input, length))).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("PackStream 字符串不是有效 UTF-8", e);
        }
    }

    private static List<Object> list(DataInputStream input, int length, int depth) throws IOException {
        checkLength(input, length);
        var values = new ArrayList<Object>();
        for (int i = 0; i < length; i++) values.add(read(input, depth + 1));
        return values;
    }

    private static Map<String, Object> map(DataInputStream input, int length, int depth) throws IOException {
        checkLength(input, length);
        var values = new LinkedHashMap<String, Object>();
        for (int i = 0; i < length; i++) {
            Object key = read(input, depth + 1);
            if (!(key instanceof String name) || values.containsKey(name))
                throw new IOException("PackStream 映射键必须是不同的字符串");
            values.put(name, read(input, depth + 1));
        }
        return values;
    }

    private static void checkLength(DataInputStream input, int length) throws IOException {
        if (length < 0 || length > MAX_MESSAGE_BYTES || length > input.available())
            throw new IOException("PackStream 声明长度超过消息剩余长度");
    }

    private static void write(DataOutputStream output, Object value, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("PackStream 嵌套超过上限");
        if (value == null) {
            output.writeByte(0xC0);
        } else if (value instanceof Boolean bool) {
            output.writeByte(bool ? 0xC3 : 0xC2);
        } else if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            integer(output, ((Number) value).longValue());
        } else if (value instanceof BigInteger integer) {
            try {
                integer(output, integer.longValueExact());
            } catch (ArithmeticException e) {
                // Bolt 没有 128 位整数，超出 long 的 LARGEINT 用精确字符串传输。
                write(output, integer.toString(), depth);
            }
        } else if (value instanceof BigDecimal decimal) {
            // Bolt 没有十进制定点数类型，不能静默转 double 丢失 Doris DECIMAL 的精度。
            write(output, decimal.toString(), depth);
        } else if (value instanceof Float || value instanceof Double) {
            double number = ((Number) value).doubleValue();
            if (!Double.isFinite(number)) throw new IOException("浮点结果超出 Bolt 数值范围");
            output.writeByte(0xC1);
            output.writeDouble(number);
        } else if (value instanceof String text) {
            byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
            size(output, utf8.length, 0x80, 0xD0);
            output.write(utf8);
        } else if (value instanceof byte[] data) {
            size(output, data.length, -1, 0xCC);
            output.write(data);
        } else if (value instanceof Structure structure) {
            if (structure.fields().size() > 15) throw new IOException("Bolt 结构字段超过上限");
            output.writeByte(0xB0 | structure.fields().size());
            output.writeByte(structure.signature());
            for (Object field : structure.fields()) write(output, field, depth + 1);
        } else if (value instanceof List<?> list) {
            size(output, list.size(), 0x90, 0xD4);
            for (Object element : list) write(output, element, depth + 1);
        } else if (value instanceof Map<?, ?> map) {
            size(output, map.size(), 0xA0, 0xD8);
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String)) throw new IOException("Bolt 映射键必须是字符串");
                write(output, entry.getKey(), depth + 1);
                write(output, entry.getValue(), depth + 1);
            }
        } else {
            throw new IOException("尚不支持的 Bolt 结果类型 " + value.getClass().getSimpleName());
        }
    }

    private static void integer(DataOutputStream output, long number) throws IOException {
        if (number >= -16 && number <= 127) output.writeByte((int) number);
        else if (number >= Byte.MIN_VALUE && number <= Byte.MAX_VALUE) {
            output.writeByte(0xC8);
            output.writeByte((int) number);
        } else if (number >= Short.MIN_VALUE && number <= Short.MAX_VALUE) {
            output.writeByte(0xC9);
            output.writeShort((int) number);
        } else if (number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE) {
            output.writeByte(0xCA);
            output.writeInt((int) number);
        } else {
            output.writeByte(0xCB);
            output.writeLong(number);
        }
    }

    private static void size(DataOutputStream output, int length, int tiny, int marker8) throws IOException {
        if (tiny >= 0 && length < 16) output.writeByte(tiny | length);
        else if (length <= 255) {
            output.writeByte(marker8);
            output.writeByte(length);
        } else if (length <= 65535) {
            output.writeByte(marker8 + 1);
            output.writeShort(length);
        } else {
            output.writeByte(marker8 + 2);
            output.writeInt(length);
        }
    }
}
