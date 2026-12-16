package com.pulkit.phonelane;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Queries launcher apps off the main thread and filters them for the Apps tab. */
final class AppListHelper {
    static final class AppEntry {
        final String label;
        final String packageName;
        final Drawable icon;

        AppEntry(String label, String packageName, Drawable icon) {
            this.label = label;
            this.packageName = packageName;
            this.icon = icon;
        }
    }

    private AppListHelper() {}

    static List<AppEntry> loadLauncherApps(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> infos = pm.queryIntentActivities(query, 0);
        String self = ctx.getPackageName();
        Set<String> seen = new HashSet<>();
        List<AppEntry> out = new ArrayList<>();
        for (ResolveInfo info : infos) {
            if (info.activityInfo == null) {
                continue;
            }
            String pkg = info.activityInfo.packageName;
            if (pkg == null || pkg.equals(self) || !seen.add(pkg)) {
                continue;
            }
            CharSequence rawLabel = info.loadLabel(pm);
            String label = rawLabel != null ? rawLabel.toString().trim() : pkg;
            Drawable icon = info.loadIcon(pm);
            out.add(new AppEntry(label.isEmpty() ? pkg : label, pkg, icon));
        }
        Collections.sort(out, Comparator.comparing(a -> a.label.toLowerCase(Locale.US)));
        return out;
    }

    static boolean isAppOn(Context ctx, String pkg) {
        return VpnState.isPrivateDnsApp(ctx, pkg) || VpnState.isFallbackApp(ctx, pkg);
    }

    static int countAppsOn(Context ctx, List<AppEntry> all) {
        int count = 0;
        for (AppEntry entry : all) {
            if (isAppOn(ctx, entry.packageName)) {
                count++;
            }
        }
        return count;
    }

    static List<AppEntry> filterApps(
            Context ctx, List<AppEntry> all, boolean onlyOn, String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.US);
        if (!onlyOn && q.isEmpty()) {
            return all;
        }
        List<AppEntry> out = new ArrayList<>();
        for (AppEntry entry : all) {
            if (onlyOn && !isAppOn(ctx, entry.packageName)) {
                continue;
            }
            if (!q.isEmpty()
                    && !entry.label.toLowerCase(Locale.US).contains(q)
                    && !entry.packageName.toLowerCase(Locale.US).contains(q)) {
                continue;
            }
            out.add(entry);
        }
        return out;
    }
}
