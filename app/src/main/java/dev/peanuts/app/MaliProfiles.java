package dev.peanuts.app;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;

/**
 * Dynamic remote Mali SoC+Title profile database fetched from GitHub (mali_profiles.json).
 * Priority order is always: user env.txt / Game settings > remote mali_profiles.json > built-in SocAutoTune.
 */
public final class MaliProfiles {
    private MaliProfiles() {}

    static final String REMOTE_URL = "https://raw.githubusercontent.com/Assunzain/peanuts-native/mali/mali_profiles.json";
    private static final String CACHE_FILE = "mali_profiles_cache.json";
    private static final String PREF_FETCH_MS = "mali_profiles_fetch_ms";
    private static final long TTL_MS = 6L * 60L * 60L * 1000L;
    private static final int CONNECT_MS = 8000, READ_MS = 8000, MAX_BYTES = 512 << 10;
    private static volatile boolean fetchInFlight;

    private static File cacheFile(Context c) {
        return new File(c.getFilesDir(), CACHE_FILE);
    }

    /** Refresh silently in the background at app start if the cache is older than 6 hours. */
    public static void refreshAsync(Context c) {
        if (c == null || fetchInFlight) return;
        Context app = c.getApplicationContext();
        long last = Prefs.of(app).getLong(PREF_FETCH_MS, 0L);
        long now = System.currentTimeMillis();
        if (last > 0L && now - last < TTL_MS && cacheFile(app).isFile()) return;
        fetchInFlight = true;
        new Thread(() -> {
            try {
                fetchAndSave(app);
            } catch (IOException | JSONException | RuntimeException ignored) {
                // Non-fatal: built-in SocAutoTune or cached profiles continue working offline.
            } finally {
                fetchInFlight = false;
            }
        }, "peanuts-mali-profiles").start();
    }

    /** Force-refresh on user tap and report the result on the UI thread. */
    public static void refreshNow(Activity a, Runnable onDone) {
        if (a == null || a.isFinishing()) return;
        Context app = a.getApplicationContext();
        Handler ui = new Handler(Looper.getMainLooper());
        Toast.makeText(a, I18n.t("Syncing Mali profiles...", "Sincronizando perfiles Mali..."), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String msg;
            try {
                String ver = fetchAndSave(app);
                msg = I18n.t("Mali profiles updated (" + ver + ")", "Perfiles Mali actualizados (" + ver + ")");
            } catch (Exception e) {
                msg = I18n.t("Could not sync Mali profiles (offline or up to date)", "No se pudieron sincronizar los perfiles (sin red o sin cambios)");
            }
            String finalMsg = msg;
            ui.post(() -> {
                if (!a.isFinishing()) Toast.makeText(a, finalMsg, Toast.LENGTH_SHORT).show();
                if (onDone != null) onDone.run();
            });
        }, "valhall-mali-profiles-now").start();
    }

    private static String fetchAndSave(Context app) throws IOException, JSONException {
        URL u = new URL(REMOTE_URL);
        HttpsURLConnection conn = (HttpsURLConnection) u.openConnection();
        conn.setRequestProperty("User-Agent", "PeanutsNative-profiles");
        conn.setRequestProperty("Cache-Control", "no-cache");
        conn.setConnectTimeout(CONNECT_MS);
        conn.setReadTimeout(READ_MS);
        String body;
        try {
            if (conn.getResponseCode() != 200) throw new IOException("HTTP " + conn.getResponseCode());
            try (InputStream in = conn.getInputStream()) {
                byte[] bytes = Streams.readAll(in);
                if (bytes.length > MAX_BYTES) throw new IOException("mali_profiles.json too large");
                body = new String(bytes, StandardCharsets.UTF_8);
            }
        } finally {
            conn.disconnect();
        }
        JSONObject root = new JSONObject(body);
        if (!root.has("profiles")) throw new JSONException("missing profiles");
        String version = root.optString("updated", root.optString("version", "ok"));
        File f = cacheFile(app);
        File tmp = new File(app.getFilesDir(), CACHE_FILE + ".tmp");
        Files.write(tmp.toPath(), body.getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(f)) Files.write(f.toPath(), body.getBytes(StandardCharsets.UTF_8));
        Prefs.of(app).edit().putLong(PREF_FETCH_MS, System.currentTimeMillis()).apply();
        return version;
    }

    /** Remote env lines (`KEY=VALUE`) matching the title ID (or `"*"`) and SoC/tier, or empty list offline. */
    private static boolean supportedPeanutsSwitch(String key) {
        return "DM_FPS_LIMIT".equals(key)
                || "PN_AUDIO_FOLLOW".equals(key)
                || "DM_MEM_FILEBACK".equals(key)
                || "DM_MEM_FILEBACK_KINDS".equals(key)
                || "DM_THERMAL_CAP".equals(key);
    }

    static List<String> envFor(Context c, String titleId, SocAutoTune.ChipInfo chip) {
        if (c == null || chip == null || !chip.armGpu) return Collections.emptyList();
        File f = cacheFile(c);
        if (!f.isFile()) return Collections.emptyList();
        try {
            String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(txt);
            JSONArray arr = root.optJSONArray("profiles");
            if (arr == null) return Collections.emptyList();
            String id = titleId == null ? "" : titleId.trim().toUpperCase(Locale.ROOT);
            String soc = chip.socRaw == null ? "" : chip.socRaw.trim().toUpperCase(Locale.ROOT);
            String gpu = chip.gpuName == null ? "" : chip.gpuName.trim().toUpperCase(Locale.ROOT);
            String tier = chip.tier == null ? "" : chip.tier.name();
            List<String> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.optJSONObject(i);
                if (p == null) continue;
                String pTitle = p.optString("title", "*").trim().toUpperCase(Locale.ROOT);
                if (!"*".equals(pTitle) && !pTitle.equals(id)) continue;
                String pSoc = p.optString("soc", "").trim().toUpperCase(Locale.ROOT);
                if (!pSoc.isEmpty() && !soc.contains(pSoc) && !gpu.contains(pSoc)) continue;
                String pTier = p.optString("tier", "").trim().toUpperCase(Locale.ROOT);
                if (!pTier.isEmpty() && !pTier.equals(tier)) continue;
                JSONArray env = p.optJSONArray("env");
                if (env == null) continue;
                for (int k = 0; k < env.length(); k++) {
                    String line = env.optString(k, "").trim();
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String key = line.substring(0, eq).trim();
                    if (supportedPeanutsSwitch(key)) out.add(line);
                }
            }
            return out;
        } catch (IOException | JSONException | RuntimeException e) {
            return Collections.emptyList();
        }
    }

    public static String statusSummary(Context c) {
        if (c == null) return I18n.t("Built-in profiles", "Perfiles integrados");
        File f = cacheFile(c);
        if (!f.isFile()) return I18n.t("Built-in (tap Sync to fetch remote Mali rules)", "Integrados (pulsa Sincronizar para descargar reglas remotas)");
        try {
            JSONObject root = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            int n = root.optJSONArray("profiles") != null ? root.optJSONArray("profiles").length() : 0;
            String upd = root.optString("updated", "ok");
            return I18n.t("Remote synced (" + upd + ", " + n + " rules)", "Remotos sincronizados (" + upd + ", " + n + " reglas)");
        } catch (IOException | JSONException | RuntimeException e) {
            return I18n.t("Built-in profiles", "Perfiles integrados");
        }
    }
}
