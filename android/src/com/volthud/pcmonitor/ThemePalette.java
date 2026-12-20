package com.volthud.pcmonitor;

import android.graphics.Color;

public final class ThemePalette {
    public final String name;
    public final boolean isLight;
    public final int bg;
    public final int card;
    public final int cardAlt;
    public final int border;
    public final int dotOff;
    public final int textPrimary;
    public final int textMuted;
    public final int accentA;   // Primary stark foreground (White / Obsidian)
    public final int accentB;   // Secondary subtle silver/grey
    public final int accentC;   // Signature Nothing Red
    public final int ok;
    public final int warn;
    public final int hot;

    public ThemePalette(
            String name,
            boolean isLight,
            int bg, int card, int cardAlt, int border, int dotOff,
            int textPrimary, int textMuted,
            int accentA, int accentB, int accentC,
            int ok, int warn, int hot) {
        this.name = name;
        this.isLight = isLight;
        this.bg = bg;
        this.card = card;
        this.cardAlt = cardAlt;
        this.border = border;
        this.dotOff = dotOff;
        this.textPrimary = textPrimary;
        this.textMuted = textMuted;
        this.accentA = accentA;
        this.accentB = accentB;
        this.accentC = accentC;
        this.ok = ok;
        this.warn = warn;
        this.hot = hot;
    }

    public int tempColor(float celsius) {
        if (celsius <= 0f) return textMuted;
        if (celsius < 72f) return accentA;
        if (celsius < 84f) return warn;
        return accentC;
    }

    public static final ThemePalette[] ALL = new ThemePalette[] {
        // 1. Iconic Nothing OS Dark (Pure OLED black + stark white + Nothing Red)
        new ThemePalette(
            "NOTHING DARK",
            false,
            Color.parseColor("#000000"),
            Color.parseColor("#0E0E10"),
            Color.parseColor("#141417"),
            Color.parseColor("#27272B"),
            Color.parseColor("#232327"),
            Color.parseColor("#FFFFFF"),
            Color.parseColor("#8A8A92"),
            Color.parseColor("#FFFFFF"),
            Color.parseColor("#A1A1AA"),
            Color.parseColor("#D71921"),
            Color.parseColor("#FFFFFF"),
            Color.parseColor("#F5A623"),
            Color.parseColor("#D71921")
        ),
        // 2. Iconic Nothing OS Light (Paper widget white + ink black + Nothing Red)
        new ThemePalette(
            "NOTHING LIGHT",
            true,
            Color.parseColor("#EFEFEB"),
            Color.parseColor("#FFFFFF"),
            Color.parseColor("#F6F6F2"),
            Color.parseColor("#D4D4CE"),
            Color.parseColor("#E1E1DB"),
            Color.parseColor("#111113"),
            Color.parseColor("#6E6E76"),
            Color.parseColor("#111113"),
            Color.parseColor("#52525B"),
            Color.parseColor("#D71921"),
            Color.parseColor("#111113"),
            Color.parseColor("#D97706"),
            Color.parseColor("#D71921")
        ),
        // 3. Glyph Slate (Matte graphite + crisp ice white + signal red)
        new ThemePalette(
            "GLYPH SLATE",
            false,
            Color.parseColor("#090A0C"),
            Color.parseColor("#131518"),
            Color.parseColor("#181B20"),
            Color.parseColor("#2C313A"),
            Color.parseColor("#252930"),
            Color.parseColor("#F4F4F6"),
            Color.parseColor("#7D8592"),
            Color.parseColor("#E8ECEF"),
            Color.parseColor("#9BA3B0"),
            Color.parseColor("#FF2E36"),
            Color.parseColor("#D9FCE6"),
            Color.parseColor("#FBBF24"),
            Color.parseColor("#FF2E36")
        ),
        // 4. Dot Amber (Pure black + warm paper + retro matrix amber)
        new ThemePalette(
            "DOT AMBER",
            false,
            Color.parseColor("#000000"),
            Color.parseColor("#100E0C"),
            Color.parseColor("#16130F"),
            Color.parseColor("#2E2821"),
            Color.parseColor("#25201B"),
            Color.parseColor("#FFF4E0"),
            Color.parseColor("#968874"),
            Color.parseColor("#FFF4E0"),
            Color.parseColor("#C7B49A"),
            Color.parseColor("#FF9500"),
            Color.parseColor("#FFF4E0"),
            Color.parseColor("#FF9500"),
            Color.parseColor("#D71921")
        )
    };
}
