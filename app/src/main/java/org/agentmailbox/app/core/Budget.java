package org.agentmailbox.app.core;

import java.util.*;
import static org.agentmailbox.app.core.Envelope.*;

/** No Android metrics. Only a complete local raster may authorize dispatch. */
public final class Budget {
    public record Limits(int chars, int lines, int images, int mm) {
        public Limits {
            if (chars < 1 || lines < 1 || images < 0 || mm < 1) throw new IllegalArgumentException();
        }
        Limits intersect(Limits other) {
            return new Limits(Math.min(chars, other.chars), Math.min(lines, other.lines),
                    Math.min(images, other.images), Math.min(mm, other.mm));
        }
    }

    public record Policy(Limits hard, Map<Template, Limits> templates, int warningMm,
                         Map<Size, Integer> imagePercent, int heroCount,
                         int glyphDots, int lineDots, int marginDots, int borderDots, int gapDots) {
        public Policy {
            templates = Collections.unmodifiableMap(new EnumMap<>(templates));
            imagePercent = Collections.unmodifiableMap(new EnumMap<>(imagePercent));
            for (Template t : Template.values()) Objects.requireNonNull(templates.get(t));
            for (Size s : Size.values()) {
                int percent = imagePercent.get(s);
                if (percent < 1 || percent > 100) throw new IllegalArgumentException();
            }
            if (warningMm < 1 || heroCount < 0 || glyphDots < 1 || lineDots < 1
                    || marginDots < 0 || borderDots < 0 || gapDots < 0) throw new IllegalArgumentException();
        }
        public static Policy defaults() {
            Limits hard = new Limits(2000, 80, 3, 350);
            Map<Template, Limits> limits = new EnumMap<>(Template.class);
            limits.put(Template.note, new Limits(200, hard.lines, hard.images, 120));
            limits.put(Template.letter, new Limits(1000, hard.lines, hard.images, 300));
            limits.put(Template.poem, new Limits(600, 60, hard.images, 300));
            limits.put(Template.card, new Limits(300, hard.lines, 2, 180));
            Map<Size, Integer> sizes = new EnumMap<>(Size.class);
            sizes.put(Size.S, 20);
            sizes.put(Size.M, 35);
            sizes.put(Size.L, 60);
            sizes.put(Size.hero, 90);
            return new Policy(hard, limits, 200, sizes, 1, 24, 32, 12, 16, 10);
        }
    }

    /** revision covers device, offset, paper setting, render settings and asset revisions. */
    public record Profile(int widthDots, int dpi, String revision) {
        public Profile {
            if (widthDots < 1 || dpi < 1 || !revision.matches(TOKEN)) throw new IllegalArgumentException();
        }
    }
    public enum Stage { STATIC, ESTIMATE, RASTER }
    public enum Issue { TEXT, LINES, VERSE_LINES, IMAGES, HERO, LENGTH }
    public record Report(Stage stage, int chars, int lines, int images, Double mm, int maxMm,
                         boolean longPaper, Set<Issue> issues, List<Integer> splitAfter) {
        public boolean over() { return !issues.isEmpty(); }
        public boolean printable() { return stage == Stage.RASTER && !over(); }
    }
    public interface Estimator { long rows(Envelope e, Profile p, Policy policy); }

    private final Policy policy;
    private final Estimator estimator;

    public Budget(Policy policy, Estimator estimator) {
        this.policy = policy;
        this.estimator = estimator;
    }
    public Budget() { this(Policy.defaults(), Budget::approximate); }
    public Limits hard() { return policy.hard; }

    public Report inspect(Envelope e, Limits account) {
        return evaluate(e, account, Stage.STATIC, null);
    }

    public Report estimate(Envelope e, Limits account, Profile p) {
        long rows = estimator.rows(e, p, policy);
        if (rows <= 0) throw new IllegalArgumentException();
        return evaluate(e, account, Stage.ESTIMATE, rows * 25.4 / p.dpi);
    }

    public Report finalCheck(Envelope e, Limits account, Raster r) {
        return evaluate(e, account, Stage.RASTER, r.rows() * 254.0 / (r.dpi() * 10.0));
    }

    private Report evaluate(Envelope e, Limits account, Stage stage, Double mm) {
        Limits system = policy.hard.intersect(account);
        Limits template = policy.templates.get(e.template);
        Limits limit = system.intersect(template);
        int chars = 0, lines = 0, verses = 0, images = 0, heroes = 0;
        for (Block b : e.blocks) {
            for (String line : b.lines()) chars += Envelope.chars(line);
            lines += b.lines().size();
            if (b.type() == Kind.verse) verses += b.lines().size();
            if (b.type() == Kind.sticker) images++;
            if (b.size() == Size.hero) heroes++;
        }
        EnumSet<Issue> issues = EnumSet.noneOf(Issue.class);
        if (chars > limit.chars) issues.add(Issue.TEXT);
        if (lines > (e.template == Template.poem ? system.lines : limit.lines)) issues.add(Issue.LINES);
        if (e.template == Template.poem && verses > template.lines) issues.add(Issue.VERSE_LINES);
        if (images > limit.images) issues.add(Issue.IMAGES);
        if (heroes > policy.heroCount) issues.add(Issue.HERO);
        if (mm != null && mm > limit.mm) issues.add(Issue.LENGTH);
        List<Integer> cuts = new ArrayList<>();
        Kind boundary = e.template == Template.poem ? Kind.verse : Kind.paragraph;
        if (!issues.isEmpty() && e.template != Template.card) {
            for (int i = 1; i < e.blocks.size(); i++)
                if (e.blocks.get(i - 1).type() == boundary && e.blocks.get(i).type() == boundary) cuts.add(i);
        }
        return new Report(stage, chars, lines, images, mm, limit.mm, mm != null && mm >= policy.warningMm,
                Collections.unmodifiableSet(issues), Collections.unmodifiableList(cuts));
    }

    private static long approximate(Envelope e, Profile p, Policy k) {
        long padding = 2L * (k.marginDots + (e.border == Border.none ? 0L : k.borderDots));
        long width = Math.max(1L, p.widthDots - padding);
        long columns = Math.max(1L, width / k.glyphDots);
        long rows = padding;
        for (Block block : e.blocks) {
            rows += k.gapDots;
            switch (block.type()) {
                case sticker -> rows += (width * k.imagePercent.get(block.size()) + 99) / 100;
                case divider, spacer -> rows += k.lineDots;
                default -> {
                    if (block.type() == Kind.heading) rows += k.gapDots;
                    for (String line : block.lines())
                        rows += Math.max(1L, (Envelope.chars(line) + columns - 1) / columns) * k.lineDots;
                }
            }
        }
        return rows;
    }
}
