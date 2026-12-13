package com.pulkit.phonelane;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import com.pulkit.phonelane.core.ThemeMode;

/** Material-You inspired color palette with API 31+ dynamic colors, Sepia, and Light/Dark fallbacks. */
public final class ThemePalette {
    public final boolean isDark;
    public final int bg;
    public final int surface;
    public final int surfaceSub;
    public final int text;
    public final int muted;
    public final int primary;
    public final int onPrimary;
    public final int stopBg;
    public final int onStop;
    public final int dotConnected;
    public final int dotWaiting;
    public final int dotStopped;

    private ThemePalette(Builder b) {
        this.isDark = b.isDark;
        this.bg = b.bg;
        this.surface = b.surface;
        this.surfaceSub = b.surfaceSub;
        this.text = b.text;
        this.muted = b.muted;
        this.primary = b.primary;
        this.onPrimary = b.onPrimary;
        this.stopBg = b.stopBg;
        this.onStop = b.onStop;
        this.dotConnected = b.dotConnected;
        this.dotWaiting = b.dotWaiting;
        this.dotStopped = b.dotStopped;
    }

    private static final class Builder {
        boolean isDark;
        int bg;
        int surface;
        int surfaceSub;
        int text;
        int muted;
        int primary;
        int onPrimary;
        int stopBg;
        int onStop;
        int dotConnected;
        int dotWaiting;
        int dotStopped;

        Builder surfaces(boolean dark, int bg, int surface, int surfaceSub) {
            this.isDark = dark;
            this.bg = bg;
            this.surface = surface;
            this.surfaceSub = surfaceSub;
            return this;
        }

        Builder ink(int text, int muted) {
            this.text = text;
            this.muted = muted;
            return this;
        }

        Builder actions(int primary, int onPrimary, int stopBg, int onStop) {
            this.primary = primary;
            this.onPrimary = onPrimary;
            this.stopBg = stopBg;
            this.onStop = onStop;
            return this;
        }

        Builder dots(int connected, int waiting, int stopped) {
            this.dotConnected = connected;
            this.dotWaiting = waiting;
            this.dotStopped = stopped;
            return this;
        }

        ThemePalette build() {
            return new ThemePalette(this);
        }
    }

    public static boolean isSystemDark(Context context) {
        int mask = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES;
    }

    public static ThemePalette resolve(Context context, ThemeMode mode) {
        ThemeMode effective = (mode == null ? ThemeMode.SYSTEM : mode).resolve(isSystemDark(context));
        if (effective == ThemeMode.SEPIA) {
            return sepia();
        }
        boolean dark = effective == ThemeMode.DARK;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return dynamicPalette(context, dark);
        }
        return dark ? fallbackDark() : fallbackLight();
    }

    private static ThemePalette dynamicPalette(Context ctx, boolean dark) {
        if (dark) {
            return new Builder()
                    .surfaces(true,
                            ctx.getColor(android.R.color.system_neutral1_900),
                            ctx.getColor(android.R.color.system_neutral1_800),
                            ctx.getColor(android.R.color.system_neutral1_700))
                    .ink(
                            ctx.getColor(android.R.color.system_neutral1_50),
                            ctx.getColor(android.R.color.system_neutral2_300))
                    .actions(
                            ctx.getColor(android.R.color.system_accent1_200),
                            ctx.getColor(android.R.color.system_accent1_900),
                            0xFFF2B8B5,
                            0xFF601410)
                    .dots(0xFF81C995, 0xFFFDD663, 0xFFF28B82)
                    .build();
        }
        return new Builder()
                .surfaces(false,
                        ctx.getColor(android.R.color.system_neutral1_50),
                        ctx.getColor(android.R.color.system_neutral1_0),
                        ctx.getColor(android.R.color.system_neutral1_100))
                .ink(
                        ctx.getColor(android.R.color.system_neutral1_900),
                        ctx.getColor(android.R.color.system_neutral2_600))
                .actions(
                        ctx.getColor(android.R.color.system_accent1_600),
                        ctx.getColor(android.R.color.system_neutral1_0),
                        0xFFB3261E,
                        0xFFFFFFFF)
                .dots(0xFF188038, 0xFFE37400, 0xFFB3261E)
                .build();
    }

    private static ThemePalette fallbackLight() {
        return new Builder()
                .surfaces(false, 0xFFF5F6FA, 0xFFFFFFFF, 0xFFECEEF4)
                .ink(0xFF1A1C1E, 0xFF5E636B)
                .actions(0xFF1557B0, 0xFFFFFFFF, 0xFFB3261E, 0xFFFFFFFF)
                .dots(0xFF188038, 0xFFE37400, 0xFFB3261E)
                .build();
    }

    private static ThemePalette fallbackDark() {
        return new Builder()
                .surfaces(true, 0xFF111318, 0xFF1D2026, 0xFF282C34)
                .ink(0xFFE3E5EA, 0xFF9EA4B0)
                .actions(0xFFA8C7FA, 0xFF062E6F, 0xFFF2B8B5, 0xFF601410)
                .dots(0xFF81C995, 0xFFFDD663, 0xFFF28B82)
                .build();
    }

    private static ThemePalette sepia() {
        return new Builder()
                .surfaces(false, 0xFFF4ECD8, 0xFFFBF6EA, 0xFFEFE5CE)
                .ink(0xFF3B2F1E, 0xFF6E5D46)
                .actions(0xFF7B4E24, 0xFFFDF8EE, 0xFFA5281B, 0xFFFDF8EE)
                .dots(0xFF2E6F40, 0xFFB06000, 0xFFA5281B)
                .build();
    }

    public static GradientDrawable roundedRect(int fillColor, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        return d;
    }

    public static GradientDrawable oval(int fillColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fillColor);
        return d;
    }
}
