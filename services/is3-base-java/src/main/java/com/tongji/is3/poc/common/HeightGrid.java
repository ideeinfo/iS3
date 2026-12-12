package com.tongji.is3.poc.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;

public final class HeightGrid {
    private HeightGrid() {}

    public static final int MISSING = Integer.MIN_VALUE;

    // 存量格网不含编码字段，按原来的小端 16 位读取，不能根据字节长度猜测新编码。
    public static int[] centimetres(JsonNode grid) {
        boolean cm = grid.has("heightsCm");
        boolean wide = "int32-le-cm".equals(grid.path("heightEncoding").asText());
        if (grid.has("heightEncoding") && (!cm || !wide && !"int16-le-cm".equals(grid.get("heightEncoding").asText())))
            throw new IllegalArgumentException("高程格网编码无效");
        if (cm == grid.has("heightsM")) throw new IllegalArgumentException("高程格网须明确唯一单位");
        int width = dimension(grid.path("columns")), height = dimension(grid.path("rows"));
        long count = (long) width * height;
        String encoded = grid.path(cm ? "heightsCm" : "heightsM").asText("");
        long length = count * (wide ? 4 : 2);
        if (count > 1024 * 1024 || encoded.length() != 4 * ((length + 2) / 3))
            throw new IllegalArgumentException("高程格网尺寸无效");
        ByteBuffer buffer = ByteBuffer.wrap(Base64.getDecoder().decode(encoded)).order(ByteOrder.LITTLE_ENDIAN);
        if (buffer.remaining() != length) throw new IllegalArgumentException("高程格网长度无效");
        int[] values = new int[(int) count];
        for (int i = 0; i < values.length; i++) {
            int raw = wide ? buffer.getInt() : buffer.getShort();
            values[i] = raw == (wide ? Integer.MIN_VALUE : Short.MIN_VALUE) ? MISSING : cm ? raw : raw * 100;
        }
        return values;
    }

    private static int dimension(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 2)
            throw new IllegalArgumentException("高程格网行列数无效");
        return value.intValue();
    }

    public static boolean validRange(JsonNode grid, JsonNode range) {
        double limit = "int32-le-cm".equals(grid.path("heightEncoding").asText()) ? 21474836.47 : 327.67;
        return range.isArray() && range.size() == 2 && range.get(0).isNumber() && range.get(1).isNumber()
            && range.get(0).asDouble() >= -limit - .00499 && range.get(1).asDouble() <= limit + .00499
            && range.get(0).asDouble() <= range.get(1).asDouble();
    }

    public static void write(ObjectNode grid, int[] values) {
        boolean wide = false;
        for (int v : values) if (v != MISSING && (v <= Short.MIN_VALUE || v > Short.MAX_VALUE)) wide = true;
        ByteBuffer buffer = ByteBuffer.allocate(values.length * (wide ? 4 : 2)).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : values) {
            if (wide) buffer.putInt(v);
            else buffer.putShort(v == MISSING ? Short.MIN_VALUE : (short) v);
        }
        grid.remove("heightsM");
        grid.put("metresPerUnit", .01).put("heightEncoding", wide ? "int32-le-cm" : "int16-le-cm");
        grid.put("heightsCm", Base64.getEncoder().encodeToString(buffer.array()));
    }
}
