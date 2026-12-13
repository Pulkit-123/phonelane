package com.pulkit.phonelane.core;

import java.util.Locale;

/** User-selectable theme modes and system-dark resolution. */
public enum ThemeMode {
    SYSTEM("system"),
    LIGHT("light"),
    SEPIA("sepia"),
    DARK("dark");

    private final String key;

    ThemeMode(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    public static ThemeMode fromKey(String raw) {
        if (raw == null) {
            return SYSTEM;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        for (ThemeMode mode : values()) {
            if (mode.key.equals(norm)) {
                return mode;
            }
        }
        return SYSTEM;
    }

    /** Resolves SYSTEM to LIGHT or DARK based on the device night mode. */
    public ThemeMode resolve(boolean systemDark) {
        if (this == SYSTEM) {
            return systemDark ? DARK : LIGHT;
        }
        return this;
    }
}
