package com.ertiga.headunit;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Loads installed head unit apps off the UI thread with memory-cached PNG icons
 * and provides safe intent launchers with automatic fallbacks.
 */
public class AppHelper {

    private static final Map<String, String> ICON_CACHE = new HashMap<>();
    private static String cachedAppsJson = null;

    public static String getInstalledAppsJson(Context ctx, boolean forceRefresh) {
        if (!forceRefresh && cachedAppsJson != null) {
            return cachedAppsJson;
        }
        JSONArray arr = new JSONArray();
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent intent = new Intent(Intent.ACTION_MAIN, null);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
            if (list == null) list = new ArrayList<>();

            final String selfPkg = ctx.getPackageName();
            List<ResolveInfo> filtered = new ArrayList<>();
            for (ResolveInfo ri : list) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (selfPkg.equals(pkg)) continue;
                filtered.add(ri);
            }

            Collections.sort(filtered, new Comparator<ResolveInfo>() {
                @Override
                public int compare(ResolveInfo a, ResolveInfo b) {
                    String la = safeLabel(pm, a);
                    String lb = safeLabel(pm, b);
                    return la.compareToIgnoreCase(lb);
                }
            });

            for (ResolveInfo ri : filtered) {
                String pkg = ri.activityInfo.packageName;
                String label = safeLabel(pm, ri);
                String cat = categorizeApp(pkg, label, ri.activityInfo.applicationInfo);

                JSONObject obj = new JSONObject();
                obj.put("packageName", pkg);
                obj.put("label", label);
                obj.put("category", cat);
                obj.put("icon", getIconBase64(pm, pkg, ri));
                arr.put(obj);
            }
            cachedAppsJson = arr.toString();
        } catch (Throwable t) {
            return "[]";
        }
        return cachedAppsJson;
    }

    private static String safeLabel(PackageManager pm, ResolveInfo ri) {
        try {
            CharSequence cs = ri.loadLabel(pm);
            return cs != null ? cs.toString() : ri.activityInfo.packageName;
        } catch (Throwable t) {
            return ri.activityInfo.packageName;
        }
    }

    private static String categorizeApp(String pkg, String label, ApplicationInfo ai) {
        String p = (pkg + " " + label).toLowerCase();
        if (p.contains("map") || p.contains("waze") || p.contains("nav") || p.contains("sygic") || p.contains("here") || p.contains("osmand") || p.contains("gps")) {
            return "Navigation";
        }
        if (p.contains("music") || p.contains("spotify") || p.contains("saavn") || p.contains("gaana") || p.contains("wynk") || p.contains("radio") || p.contains("fm") || p.contains("audio") || p.contains("vlc") || p.contains("mxplayer") || p.contains("youtube") || p.contains("podcast") || p.contains("audible")) {
            return "Media";
        }
        if (p.contains("phone") || p.contains("dialer") || p.contains("contact") || p.contains("whatsapp") || p.contains("telegram") || p.contains("message") || p.contains("bluetooth") || p.contains("bt")) {
            return "Comms";
        }
        if (p.contains("setting") || p.contains("car") || p.contains("obd") || p.contains("torque") || p.contains("aux") || p.contains("camera") || p.contains("dvr") || p.contains("eq") || p.contains("dsp") || p.contains("canbus")) {
            return "Vehicle";
        }
        if (ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
            return "System";
        }
        return "Apps";
    }

    private static String getIconBase64(PackageManager pm, String pkg, ResolveInfo ri) {
        synchronized (ICON_CACHE) {
            if (ICON_CACHE.containsKey(pkg)) {
                return ICON_CACHE.get(pkg);
            }
        }
        try {
            Drawable d = ri.loadIcon(pm);
            Bitmap bmp = drawableToBitmap(d, 72);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 85, out);
            String b64 = "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
            synchronized (ICON_CACHE) {
                ICON_CACHE.put(pkg, b64);
            }
            return b64;
        } catch (Throwable t) {
            return "";
        }
    }

    private static Bitmap drawableToBitmap(Drawable drawable, int size) {
        if (drawable instanceof BitmapDrawable) {
            Bitmap b = ((BitmapDrawable) drawable).getBitmap();
            if (b != null) {
                return Bitmap.createScaledBitmap(b, size, size, true);
            }
        }
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        drawable.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
        drawable.draw(canvas);
        return bitmap;
    }

    public static boolean launchPackage(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent intent = pm.getLaunchIntentForPackage(pkg);
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static boolean launchFirstInstalled(Context ctx, String[] packages, Intent fallbackIntent) {
        for (String pkg : packages) {
            if (launchPackage(ctx, pkg)) {
                return true;
            }
        }
        if (fallbackIntent != null) {
            try {
                fallbackIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(fallbackIntent);
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public static boolean openNavigation(Context ctx, double lat, double lon, String query) {
        try {
            Uri uri;
            if (query != null && !query.trim().isEmpty()) {
                uri = Uri.parse("geo:0,0?q=" + Uri.encode(query.trim()));
            } else if (lat != 0.0 || lon != 0.0) {
                uri = Uri.parse("geo:" + lat + "," + lon + "?z=16");
            } else {
                uri = Uri.parse("geo:0,0?q=petrol+pump+near+me");
            }
            Intent geo = new Intent(Intent.ACTION_VIEW, uri);
            geo.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(geo);
            return true;
        } catch (Throwable ignored) {
            return launchFirstInstalled(ctx, new String[]{
                    "com.google.android.apps.maps",
                    "com.waze",
                    "com.mappls.android.mmi",
                    "com.here.app.maps",
                    "net.osmand"
            }, null);
        }
    }
}
