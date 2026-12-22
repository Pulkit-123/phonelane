package com.pulkit.phonelane;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import com.pulkit.phonelane.core.ThemeMode;

/** Accessible Light, Sepia, and Dark palettes with uniform accent polarity and focus rings. */
public final class ThemePalette {
    private static Typeface weight400;
    private static Typeface weight600;

    public final boolean isDark;
    public final int bg;
    public final int surface;
    public final int surfaceSub;
    public final int text;
    public final int muted;
    public final int border;
    public final int primary;
    public final int onPrimary;
    public final int accentText;
    public final int stopBg;
    public final int onStop;
    public final int errorText;
    public final int dotConnected;
    public final int dotWaiting;
    public final int dotStopped;
    public final int dotError;
    public final int switchTrackOff;
    public final int switchThumbOff;

    private ThemePalette(Builder b) {
        this.isDark = b.isDark;
        this.bg = b.bg;
        this.surface = b.surface;
        this.surfaceSub = b.surfaceSub;
        this.text = b.text;
        this.muted = b.muted;
        this.border = b.border;
        this.primary = b.primary;
        this.onPrimary = b.onPrimary;
        this.accentText = b.accentText;
        this.stopBg = b.stopBg;
        this.onStop = b.onStop;
        this.errorText = b.errorText;
        this.dotConnected = b.dotConnected;
        this.dotWaiting = b.dotWaiting;
        this.dotStopped = b.dotStopped;
        this.dotError = b.dotError;
        this.switchTrackOff = b.switchTrackOff;
        this.switchThumbOff = b.switchThumbOff;
    }

    private static final class Builder {
        boolean isDark;
        int bg;
        int surface;
        int surfaceSub;
        int text;
        int muted;
        int border;
        int primary;
        int onPrimary;
        int accentText;
        int stopBg;
        int onStop;
        int errorText;
        int dotConnected;
        int dotWaiting;
        int dotStopped;
        int dotError;
        int switchTrackOff;
        int switchThumbOff;

        Builder surfaces(boolean dark, int bg, int surface, int surfaceSub) {
            this.isDark = dark;
            this.bg = bg;
            this.surface = surface;
            this.surfaceSub = surfaceSub;
            return this;
        }

        Builder ink(int text, int muted, int border) {
            this.text = text;
            this.muted = muted;
            this.border = border;
            return this;
        }

        Builder actions(int primary, int onPrimary, int accentText,
                int stopBg, int onStop, int errorText) {
            this.primary = primary;
            this.onPrimary = onPrimary;
            this.accentText = accentText;
            this.stopBg = stopBg;
            this.onStop = onStop;
            this.errorText = errorText;
            return this;
        }

        Builder dots(int connected, int waiting, int stopped, int error) {
            this.dotConnected = connected;
            this.dotWaiting = waiting;
            this.dotStopped = stopped;
            this.dotError = error;
            return this;
        }

        Builder switches(int trackOff, int thumbOff) {
            this.switchTrackOff = trackOff;
            this.switchThumbOff = thumbOff;
            return this;
        }

        ThemePalette build() {
            return new ThemePalette(this);
        }
    }

    public static Typeface fontWeight(boolean semibold) {
        if (semibold) {
            if (weight600 == null) {
                weight600 = Typeface.create(Typeface.DEFAULT, 600, false);
            }
            return weight600;
        }
        if (weight400 == null) {
            weight400 = Typeface.create(Typeface.DEFAULT, 400, false);
        }
        return weight400;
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
            int accentFill = ctx.getColor(android.R.color.system_accent1_600);
            int accentInk = ctx.getColor(android.R.color.system_accent1_200);
            int neutralBorder = ctx.getColor(android.R.color.system_neutral2_400);
            return new Builder()
                    .surfaces(true,
                            ctx.getColor(android.R.color.system_neutral1_900),
                            ctx.getColor(android.R.color.system_neutral1_800),
                            ctx.getColor(android.R.color.system_neutral1_700))
                    .ink(
                            ctx.getColor(android.R.color.system_neutral1_50),
                            ctx.getColor(android.R.color.system_neutral2_200),
                            neutralBorder)
                    .actions(accentFill, ctx.getColor(android.R.color.system_neutral1_0), accentInk,
                            0xFFB3261E, 0xFFFFFFFF, 0xFFF28B82)
                    .dots(0xFF81C995, 0xFFFDD663, 0xFF9AA0A6, 0xFFF28B82)
                    .switches(neutralBorder, ctx.getColor(android.R.color.system_neutral1_50))
                    .build();
        }
        int accentFill = ctx.getColor(android.R.color.system_accent1_600);
        int neutralBorder = ctx.getColor(android.R.color.system_neutral2_500);
        return new Builder()
                .surfaces(false,
                        ctx.getColor(android.R.color.system_neutral1_50),
                        ctx.getColor(android.R.color.system_neutral1_0),
                        ctx.getColor(android.R.color.system_neutral1_100))
                .ink(
                        ctx.getColor(android.R.color.system_neutral1_900),
                        ctx.getColor(android.R.color.system_neutral2_600),
                        neutralBorder)
                .actions(accentFill, ctx.getColor(android.R.color.system_neutral1_0), accentFill,
                        0xFFB3261E, 0xFFFFFFFF, 0xFFB3261E)
                .dots(0xFF188038, 0xFFB06000, 0xFF6C727A, 0xFFB3261E)
                .switches(neutralBorder, 0xFFFFFFFF)
                .build();
    }

    private static ThemePalette fallbackLight() {
        return new Builder()
                .surfaces(false, 0xFFF5F6FA, 0xFFFFFFFF, 0xFFECEEF4)
                .ink(0xFF1A1C1E, 0xFF525760, 0xFF727780)
                .actions(0xFF1557B0, 0xFFFFFFFF, 0xFF1557B0,
                        0xFFB3261E, 0xFFFFFFFF, 0xFFB3261E)
                .dots(0xFF188038, 0xFFB06000, 0xFF6C727A, 0xFFB3261E)
                .switches(0xFF767B84, 0xFFFFFFFF)
                .build();
    }

    private static ThemePalette fallbackDark() {
        return new Builder()
                .surfaces(true, 0xFF111318, 0xFF1D2026, 0xFF282C34)
                .ink(0xFFE8EAF0, 0xFFA8AEBA, 0xFF78808F)
                .actions(0xFF1E5FC2, 0xFFFFFFFF, 0xFF8AB4F8,
                        0xFFB3261E, 0xFFFFFFFF, 0xFFF28B82)
                .dots(0xFF81C995, 0xFFFDD663, 0xFF9AA0A6, 0xFFF28B82)
                .switches(0xFF78808F, 0xFFE8EAF0)
                .build();
    }

    private static ThemePalette sepia() {
        return new Builder()
                .surfaces(false, 0xFFF4ECD8, 0xFFFBF6EA, 0xFFEFE5CE)
                .ink(0xFF3B2F1E, 0xFF5F4F39, 0xFF7D6B53)
                .actions(0xFF7B4E24, 0xFFFDF8EE, 0xFF7B4E24,
                        0xFFA5281B, 0xFFFDF8EE, 0xFFA5281B)
                .dots(0xFF2E6F40, 0xFF9A5500, 0xFF7D6B53, 0xFFA5281B)
                .switches(0xFF7D6B53, 0xFFFDF8EE)
                .build();
    }

    public static GradientDrawable roundedRect(int fillColor, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        return d;
    }

    public static GradientDrawable strokedRect(
            int fillColor, int strokeColor, float radiusPx, int strokeWidthPx) {
        GradientDrawable d = roundedRect(fillColor, radiusPx);
        d.setStroke(strokeWidthPx, strokeColor);
        return d;
    }

    public static StateListDrawable focusableRect(
            int fillColor,
            int borderColor,
            int focusColor,
            float radiusPx,
            int borderWidthPx,
            int focusWidthPx) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(
                new int[] {android.R.attr.state_focused},
                strokedRect(fillColor, focusColor, radiusPx, focusWidthPx));
        sld.addState(
                new int[] {},
                borderWidthPx > 0
                        ? strokedRect(fillColor, borderColor, radiusPx, borderWidthPx)
                        : roundedRect(fillColor, radiusPx));
        return sld;
    }

    public static GradientDrawable oval(int fillColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fillColor);
        return d;
    }

    @SuppressWarnings("deprecation")
    public static void enableEdgeToEdge(Activity activity) {
        Window w = activity.getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        if (Build.VERSION.SDK_INT < 35) {
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
        }
    }

    @SuppressWarnings("deprecation")
    public static void applySystemBarAppearance(Activity activity, boolean dark) {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = activity.getWindow().getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(dark ? 0 : mask, mask);
            }
            return;
        }
        View decor = activity.getWindow().getDecorView();
        int flags = decor.getSystemUiVisibility();
        int lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        decor.setSystemUiVisibility(dark ? (flags & ~lightFlags) : (flags | lightFlags));
    }

    @SuppressWarnings("deprecation")
    public static int[] systemInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets sys = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            return new int[] {sys.left, sys.top, sys.right, sys.bottom};
        }
        return new int[] {
            insets.getSystemWindowInsetLeft(),
            insets.getSystemWindowInsetTop(),
            insets.getSystemWindowInsetRight(),
            insets.getSystemWindowInsetBottom()
        };
    }
}
