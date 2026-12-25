package org.agentmailbox.app.core;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.*;

/** Envelope v1 stays closed. Only the outer RPC document uses general JSON values. */
final class Json {
    private final String input;
    private int at;

    private final boolean rpc;
    private Json(String input, boolean rpc) { this.input = input; this.rpc = rpc; }

    static Map<String, Object> read(byte[] bytes) {
        return object(parse(bytes, false));
    }

    static Object readRpc(byte[] bytes) { return parse(bytes, true); }

    private static Object parse(byte[] bytes, boolean rpc) {
        try {
            Json parser = new Json(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(), rpc);
            Object value = parser.value(0);
            parser.space();
            check(parser.at == parser.input.length());
            return value;
        } catch (CharacterCodingException badUtf8) {
            throw new IllegalArgumentException("INVALID_FORMAT", badUtf8);
        }
    }

    static void check(boolean ok) {
        if (!ok) throw new IllegalArgumentException("INVALID_FORMAT");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object v) {
        check(v instanceof Map);
        return (Map<String, Object>) v;
    }

    static List<?> array(Object v) {
        check(v instanceof List);
        return (List<?>) v;
    }

    static String str(Object v) {
        check(v instanceof String);
        return (String) v;
    }

    static int number(Object v) {
        check(v instanceof Integer);
        return (int) v;
    }

    private void space() {
        while (at < input.length() && " \r\n\t".indexOf(input.charAt(at)) >= 0) at++;
    }

    private boolean take(char c) {
        if (at == input.length() || input.charAt(at) != c) return false;
        at++;
        return true;
    }

    private Object value(int depth) {
        space();
        check(depth <= 12 && at < input.length());
        if (take('{')) {
            Map<String, Object> map = new TreeMap<>();
            space();
            if (!take('}')) {
                do {
                    space();
                    String key = string();
                    space();
                    check(take(':') && !map.containsKey(key));
                    map.put(key, value(depth + 1));
                    space();
                } while (take(','));
                check(take('}'));
            }
            return map;
        }
        if (take('[')) {
            List<Object> items = new ArrayList<>();
            space();
            if (!take(']')) {
                do {
                    items.add(value(depth + 1));
                    space();
                } while (take(','));
                check(take(']'));
            }
            return items;
        }
        if (input.charAt(at) == '"') return string();
        if (rpc) {
            if (input.startsWith("true", at)) { at += 4; return true; }
            if (input.startsWith("false", at)) { at += 5; return false; }
            if (input.startsWith("null", at)) { at += 4; return null; }
            int begin = at;
            while (at < input.length() && "-+0123456789.eE".indexOf(input.charAt(at)) >= 0) at++;
            check(at - begin <= 64);
            String number = input.substring(begin, at);
            check(number.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?"));
            return new java.math.BigDecimal(number);
        }
        int start = at;
        while (at < input.length() && input.charAt(at) >= '0' && input.charAt(at) <= '9') at++;
        check(at > start && (at == start + 1 || input.charAt(start) != '0'));
        try {
            return Integer.parseInt(input.substring(start, at));
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException("INVALID_FORMAT", overflow);
        }
    }

    private String string() {
        check(take('"'));
        StringBuilder s = new StringBuilder();
        while (!take('"')) {
            check(at < input.length());
            char c = input.charAt(at++);
            check(c >= 32);
            if (c == '\\') {
                check(at < input.length());
                c = input.charAt(at++);
                if (c == 'u') {
                    int code = 0;
                    for (int i = 0; i < 4; i++) {
                        check(at < input.length());
                        char hex = input.charAt(at++);
                        int digit = Character.digit(hex, 16);
                        check(hex < 128 && digit >= 0);
                        code = code * 16 + digit;
                    }
                    c = (char) code;
                } else {
                    int i = "\"\\/nrtbf".indexOf(c);
                    check(i >= 0);
                    c = "\"\\/\n\r\t\b\f".charAt(i);
                }
            }
            s.append(c);
        }
        String raw = rpc ? s.toString() : s.toString().replace("\r\n", "\n").replace('\r', '\n');
        for (int i = 0; i < raw.length();) {
            int cp = raw.codePointAt(i);
            check(cp < 0xd800 || cp > 0xdfff);
            if (!rpc) check((cp == 10 || !Character.isISOControl(cp)) && cp != 0x2028 && cp != 0x2029);
            i += Character.charCount(cp);
        }
        return rpc ? raw : Normalizer.normalize(raw, Normalizer.Form.NFC);
    }

    static String encode(Object value) {
        return encode(value, false);
    }

    static String encodeRpc(Object value) { return encode(value, true); }

    private static String encode(Object value, boolean rpc) {
        if (rpc && (value == null || value instanceof Boolean || value instanceof Number))
            return String.valueOf(value);
        if (value instanceof Integer i && i >= 0) return i.toString();
        if (value instanceof String s) {
            StringBuilder out = new StringBuilder(s.length() + 2).append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\n') out.append("\\n");
                else if (c < 32) out.append("\\u00").append(Integer.toHexString(256 + c), 1, 3);
                else {
                    if (c == '"' || c == '\\') out.append('\\');
                    out.append(c);
                }
            }
            return out.append('"').toString();
        }
        if (value instanceof List<?> list) {
            StringJoiner out = new StringJoiner(",", "[", "]");
            for (Object v : list) out.add(encode(v, rpc));
            return out.toString();
        }
        StringJoiner out = new StringJoiner(",", "{", "}");
        new TreeMap<>(object(value)).forEach((k, v) -> out.add(encode(k, rpc) + ":" + encode(v, rpc)));
        return out.toString();
    }

    static String digest(String s) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder();
            for (byte b : hash) result.append(Integer.toHexString(256 + (b & 255)).substring(1));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
