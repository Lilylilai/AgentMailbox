package org.agentmailbox.app.core;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.time.format.DateTimeParseException;
import java.util.*;

import static org.agentmailbox.app.core.Json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Immutable, validated wire data. Claimed identity is never a principal. */
public final class Envelope {
    public enum Template { note, letter, poem, card }
    public enum Kind { heading, salutation, paragraph, verse, closing, signature, date, sticker, divider, spacer }
    public enum Size { S, M, L, hero }
    public enum Slot { title_side, above_body, below_body, footer_left, footer_right, center }
    public enum Border {
        none, fine, tile,
        mailbox_border_vintage_full_v1,
        mailbox_border_vintage_corners_v1,
        mailbox_border_fresh_full_v1,
        mailbox_border_fresh_corners_v1,
        mailbox_border_flourish_top_bottom_v1,
        mailbox_border_ribbon_top_bottom_v1;

        static List<String> catalogIds() {
            List<String> ids = new ArrayList<>();
            for (Border b : values()) if (b != none && b != fine && b != tile) ids.add(b.name());
            return Collections.unmodifiableList(ids);
        }
    }
    public enum TextSize {
        compact(16,1.45), standard(18,1.50), large(22,1.45), display(28,1.35);
        public final int dots;
        public final double leading;
        TextSize(int dots,double leading) { this.dots=dots; this.leading=leading; }
        public static TextSize defaultFor(Kind kind) {
            return switch(kind) {
                case heading -> large;
                case date,signature -> compact;
                case sticker,divider,spacer -> null;
                default -> standard;
            };
        }
        public boolean allowed(Kind kind) {
            return defaultFor(kind)!=null && (this!=display || kind==Kind.heading);
        }
        static Map<String,Object> profile() {
            var sizes=new TreeMap<String,Object>();
            var allowed=new TreeMap<String,Object>();
            var defaults=new TreeMap<String,Object>();
            for (TextSize s:values()) sizes.put(s.name(),Map.of("dots",s.dots,"leading",s.leading));
            for (Kind kind:Kind.values()) {
                var options=new ArrayList<String>();
                for (TextSize s:values()) if (s.allowed(kind)) options.add(s.name());
                allowed.put(kind.name(),options);
                if (defaultFor(kind)!=null) defaults.put(kind.name(),defaultFor(kind).name());
            }
            return Map.of("profile","thermal-density-1","default_body",standard.name(),
                    "minimum_safe_size",compact.name(),"minimum_safe_dots",compact.dots,
                    "sizes",sizes,"allowed_by_block",allowed,"defaults",defaults);
        }
    }
    // Resolved defaults are deliberately never written back into the signed wire map.
    public record Block(Kind type, List<String> lines, String asset, Size size, Slot slot, TextSize textSize) {
        public Block { lines = Collections.unmodifiableList(new ArrayList<>(lines)); }
    }
    public record Part(String parentJobId, int index, int count) {}

    public static final int MAX_BYTES = 65536;
    static final String ID = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    static final String TOKEN = "[A-Za-z0-9_-]{1,64}";
    private static final String HEX = "[0-9a-f]{64}";
    private final String wire;
    public final String id, claimedAgent, hash, reprintOf, senderHint;
    public final Instant createdAt, expiresAt;
    public final Template template;
    public final Border border;
    public final Part part;
    public final List<Block> blocks;

    public byte[] bytes() { return wire.getBytes(UTF_8); }
    public static Envelope parse(byte[] bytes) { return decode(bytes, false); }
    /** Only for composing a new local envelope, never for accepting a delivery. */
    public static Envelope seal(byte[] unsignedJson) { return decode(unsignedJson, true); }

    private static Envelope decode(byte[] bytes, boolean compose) {
        limit(bytes.length <= MAX_BYTES);
        Map<String, Object> m = read(bytes);
        if (number(m.get("schema_version")) != 1) throw new IllegalArgumentException("UNSUPPORTED_VERSION");
        fields(m, "schema_version job_id agent_id source created_at expires_at template_id blocks border " +
                "content_hash sender_hint signature parent_job_id split reprint_of");
        String supplied = m.containsKey("content_hash") ? str(m.remove("content_hash")) : null;
        Object signature = m.remove("signature");
        String hash = digest(encode(m));
        if (compose) check(supplied == null && signature == null);
        else {
            check(supplied != null && supplied.matches(HEX));
            if (!hash.equals(supplied)) throw new IllegalArgumentException("HASH_MISMATCH");
        }
        m.put("content_hash", hash);
        if (signature != null) {
            check(str(signature).matches("[A-Za-z0-9_-]{1,512}"));
            m.put("signature", signature);
        }
        return new Envelope(m, hash);
    }

    private Envelope(Map<String, Object> m, String hash) {
        this.hash = hash;
        id = token(m, "job_id", ID);
        check(m.containsKey("agent_id") != m.containsKey("source"));
        claimedAgent = m.containsKey("agent_id") ? token(m, "agent_id", TOKEN) : null;
        if (claimedAgent == null) check("manual".equals(m.get("source")));
        senderHint = m.containsKey("sender_hint") ? str(m.get("sender_hint")) : null;
        if (senderHint != null) check(chars(senderHint) <= 64 && !senderHint.contains("\n"));
        createdAt = time(str(m.get("created_at")));
        expiresAt = time(str(m.get("expires_at")));
        check(expiresAt.isAfter(createdAt));
        template = choice(Template.class, m.get("template_id"));
        border = choice(Border.class, m.get("border"));
        reprintOf = m.containsKey("reprint_of") ? token(m, "reprint_of", ID) : null;
        check(!id.equals(reprintOf));
        check(m.containsKey("split") == m.containsKey("parent_job_id"));
        if (m.containsKey("split")) {
            Map<String, Object> split = object(m.get("split"));
            fields(split, "index count");
            part = new Part(token(m, "parent_job_id", ID), number(split.get("index")), number(split.get("count")));
            check(!id.equals(part.parentJobId) && part.index >= 1 && part.index <= part.count
                    && part.count >= 2 && part.count <= 256);
        } else part = null;
        List<Block> result = new ArrayList<>();
        int text = 0, lines = 0, images = 0;
        List<?> raw = array(m.get("blocks"));
        check(!raw.isEmpty());
        limit(raw.size() <= 256);
        for (Object item : raw) {
            Block block = block(object(item));
            for (String line : block.lines) text += chars(line);
            lines += block.lines.size();
            if (block.asset != null) images++;
            limit(text <= 8192 && lines <= 512 && images <= 16);
            result.add(block);
        }
        blocks = Collections.unmodifiableList(result);
        wire = encode(m);
        limit(bytes().length <= MAX_BYTES);
    }

    private static Block block(Map<String, Object> b) {
        Kind type = choice(Kind.class, b.get("type"));
        List<String> lines = new ArrayList<>();
        TextSize textSize=TextSize.defaultFor(type);
        if (b.containsKey("text_size")) {
            textSize=choice(TextSize.class,b.get("text_size"));
            check(textSize.allowed(type));
        }
        check(type==Kind.sticker || !b.containsKey("size"));
        switch (type) {
            case sticker -> {
                fields(b, "type asset_id size slot");
                return new Block(type, lines, token(b, "asset_id", TOKEN),
                        choice(Size.class, b.get("size")), choice(Slot.class, b.get("slot")),null);
            }
            case divider, spacer -> fields(b, "type");
            case verse -> {
                fields(b, "type lines text_size");
                for (Object value : array(b.get("lines"))) {
                    String line = str(value);
                    check(!line.contains("\n"));
                    lines.add(line);
                }
                check(!lines.isEmpty());
            }
            default -> {
                fields(b, "type text text_size");
                String text = str(b.get("text"));
                check(!text.isEmpty());
                Collections.addAll(lines, text.split("\n", -1));
            }
        }
        return new Block(type, lines, null, null, null,textSize);
    }

    public Envelope reprint(Instant created, Instant expires) {
        Map<String, Object> data = read(bytes());
        data.remove("signature");
        data.remove("content_hash");
        data.put("job_id", UUID.randomUUID().toString());
        data.put("reprint_of", id);
        data.put("created_at", created.truncatedTo(ChronoUnit.SECONDS).toString());
        data.put("expires_at", expires.truncatedTo(ChronoUnit.SECONDS).toString());
        return seal(encode(data).getBytes(UTF_8));
    }

    private static void fields(Map<String, Object> m, String allowed) {
        if (!Arrays.asList(allowed.split(" ")).containsAll(m.keySet()))
            throw new IllegalArgumentException("UNKNOWN_FIELD");
    }

    private static String token(Map<String, Object> m, String field, String pattern) {
        String s = str(m.get(field));
        check(s.matches(pattern));
        return s;
    }

    private static <T extends Enum<T>> T choice(Class<T> type, Object v) {
        try { return Enum.valueOf(type, str(v)); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("INVALID_FORMAT", e); }
    }

    private static Instant time(String value) {
        check(value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z"));
        try {
            Instant instant = Instant.parse(value);
            check(instant.toString().equals(value));
            return instant;
        } catch (DateTimeParseException e) { throw new IllegalArgumentException("INVALID_FORMAT", e); }
    }

    static int chars(String s) { return s.codePointCount(0, s.length()); }
    private static void limit(boolean ok) {
        if (!ok) throw new IllegalArgumentException("PAYLOAD_LIMIT");
    }
}
