package dev.peanuts.app;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Per-SoC and per-game Mali optimization presets ported from Valhall Native.
 * Detects Mali/Immortalis SoCs + RAM tier and injects validated environment defaults
 * without ever overriding explicit user choices or env.txt overrides.
 */
public final class SocAutoTune {
    private SocAutoTune() {}

    static final String BOTW_TITLE_ID = "01007EF00011E000";
    static final String TOTK_TITLE_ID = "0100F2C0115B6000";
    static final String SMO_TITLE_ID = "0100000000010000";

    private static final Set<String> HEAVY_OOM_TITLES = new HashSet<>(Arrays.asList(
            BOTW_TITLE_ID,
            TOTK_TITLE_ID,
            "01007300020FA000", // Bayonetta
            "01007820196A6000", // Bayonetta 2
            "01004A4010FEA000", // Bayonetta 3
            "0100E95004038000", // Xenoblade Chronicles 2
            "010074F013262000", // Xenoblade Chronicles 3
            "0100FF500E34A000"  // Xenoblade Chronicles DE
    ));

    enum Tier {
        MALI_HIGH("Mali High", "Mali Gama Alta"),
        MALI_MID("Mali Mid", "Mali Gama Media"),
        MALI_ENTRY("Mali Entry", "Mali Gama Entrada"),
        NON_MALI("Non-Mali", "GPU no Mali");

        final String en, es;
        Tier(String en, String es) { this.en = en; this.es = es; }
        String label() { return en; }
    }

    static final class ChipInfo {
        final String socRaw, gpuName;
        final Tier tier;
        final int ramMb, availMb;
        final boolean armGpu;

        ChipInfo(String socRaw, String gpuName, Tier tier, int ramMb, int availMb, boolean armGpu) {
            this.socRaw = socRaw;
            this.gpuName = gpuName;
            this.tier = tier;
            this.ramMb = ramMb;
            this.availMb = availMb;
            this.armGpu = armGpu;
        }

        String displayChip() {
            String soc = friendlySoc(socRaw);
            String gpu = gpuName.isEmpty() ? "ARM Mali" : gpuName;
            if (!soc.isEmpty()) return soc + " · " + gpu;
            return gpu;
        }
    }

    static final class Preset {
        final ChipInfo chip;
        final String summary;
        final List<String> envLines;

        Preset(ChipInfo chip, String summary, List<String> envLines) {
            this.chip = chip;
            this.summary = summary;
            this.envLines = envLines;
        }
    }

    private static String prop(String k) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            String v = (String) get.invoke(null, k, "");
            return v == null ? "" : v.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String detectSocRaw() {
        String[] keys = {"ro.soc.model", "ro.mediatek.platform", "ro.hardware.chipname", "ro.board.platform", "ro.hardware"};
        for (String k : keys) {
            String v = prop(k);
            if (!v.isEmpty() && !"unknown".equalsIgnoreCase(v)) return v;
        }
        return Build.HARDWARE != null ? Build.HARDWARE : "";
    }

    private static String friendlySoc(String raw) {
        if (raw == null) return "";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        switch (u) {
            case "MT6991": return "Dimensity 9400";
            case "MT6989": return "Dimensity 9300";
            case "MT6985": return "Dimensity 9200";
            case "MT6983": return "Dimensity 9000";
            case "MT6899": return "Dimensity 8400";
            case "MT6878": return "Dimensity 7300";
            case "MT6897": return "Dimensity 8300";
            case "MT6896": return "Dimensity 8200";
            case "MT6895": return "Dimensity 8100/8000";
            case "MT6893": case "MT6891": return "Dimensity 1200/1100";
            case "MT6886": return "Dimensity 7200";
            case "MT6878": return "Dimensity 7300";
            case "MT6877": return "Dimensity 900/1080";
            case "MT6789": return "Helio G99";
            case "MT6785": return "Helio G90T/G95";
            case "MT6781": return "Helio G96";
            case "S5E8835": return "Exynos 1380";
            case "S5E8825": return "Exynos 1280";
            case "GS201": return "Tensor G2";
            case "ZUMA": return "Tensor G3";
            case "ZUMAPRO": return "Tensor G4";
            default:
                return raw.trim();
        }
    }

    static ChipInfo detect(Context c) {
        Map<String, String> facts = Prefs.facts(c, Recommend.SYSTEM);
        String gpuName = facts != null ? facts.getOrDefault("gpu.name", "").trim() : "";
        if (gpuName.isEmpty()) {
            String gl = GpuGl.name();
            if (gl != null) gpuName = gl.trim();
        }
        boolean armGpu = (facts != null && dev.peanuts.ui.MaliDriver.arm(facts))
                || gpuName.toUpperCase(Locale.ROOT).contains("MALI")
                || gpuName.toUpperCase(Locale.ROOT).contains("IMMORTALIS");
        String socRaw = detectSocRaw();
        int ramMb = totalRamMb(c);
        int availMb = availRamMb(c);
        Tier tier = armGpu ? classifyMali(socRaw.toUpperCase(Locale.ROOT), gpuName.toUpperCase(Locale.ROOT)) : Tier.NON_MALI;
        return new ChipInfo(socRaw, gpuName, tier, ramMb, availMb, armGpu);
    }

    private static Tier classifyMali(String socKey, String g) {
        if (socKey.equals("MT6991") || socKey.equals("MT6989") || socKey.equals("MT6985") || socKey.equals("MT6983")
                || socKey.equals("MT6899") || socKey.equals("MT6897") || socKey.equals("MT6896") || socKey.equals("MT6878")
                || socKey.equals("ZUMA") || socKey.equals("ZUMAPRO")
                || g.contains("IMMORTALIS") || g.contains("G720") || g.contains("G715") || g.contains("G710") || g.contains("G615")) {
            return Tier.MALI_HIGH;
        }
        if (socKey.equals("MT6895") || socKey.equals("MT6893") || socKey.equals("MT6891") || socKey.equals("MT6886")
                || socKey.equals("MT6877") || socKey.equals("S5E8835") || socKey.equals("S5E8825")
                || socKey.equals("GS201")
                || g.contains("G610") || g.contains("G68") || g.contains("G78") || g.contains("G77")) {
            return Tier.MALI_MID;
        }
        if (socKey.equals("MT6789") || socKey.equals("MT6785") || socKey.equals("MT6781") || socKey.equals("MT6833")
                || socKey.equals("MT6835") || g.contains("G57") || g.contains("G52")) {
            return Tier.MALI_ENTRY;
        }
        return Tier.MALI_MID;
    }

    private static int totalRamMb(Context c) {
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 0;
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return (int) (mi.totalMem / (1024L * 1024L));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static int availRamMb(Context c) {
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 0;
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return (int) (mi.availMem / (1024L * 1024L));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    static Preset forGame(Context c, String titleId) {
        ChipInfo chip = detect(c);
        List<String> lines = new ArrayList<>();
        if (chip.tier == Tier.NON_MALI) {
            return new Preset(chip, "No Mali-specific tweaks for this GPU", lines);
        }

        String id = titleId == null ? "" : titleId.trim().toUpperCase(Locale.ROOT);
        // Mali-only tuning variables from Valhall are not part of Peanuts' native env contract.
        // Keep this preset limited to supported memory, FPS and audio switches.

        // Anti-OOM guard for 6-8 GB Mali devices on heavy titles or low free RAM
        boolean oomGuard = (chip.ramMb > 0 && chip.ramMb <= 6500)
                || (chip.ramMb > 0 && chip.ramMb <= 8500 && HEAVY_OOM_TITLES.contains(id))
                || (chip.availMb > 0 && chip.availMb < 2200);
        if (oomGuard) {
            lines.add("DM_MEM_FILEBACK=1");
            lines.add("DM_MEM_FILEBACK_KINDS=shader");
        }

        String summary;
        String tierLabel = chip.tier.label();
        if (BOTW_TITLE_ID.equals(id)) {
            if (!Prefs.chosenFpsCap(c, id)) lines.add("DM_FPS_LIMIT=30");
            summary = "BOTW (" + tierLabel + "): 30 fps cap when not manually set" + (oomGuard ? " · shader memory guard" : "");
        } else if (TOTK_TITLE_ID.equals(id)) {
            if (!Prefs.chosenFpsCap(c, id)) lines.add("DM_FPS_LIMIT=30");
            summary = "TOTK (" + tierLabel + "): 30 fps cap when not manually set" + (oomGuard ? " · shader memory guard" : "");
        } else if ("0100F9F00C696000".equals(id)) {
            lines.add("PN_AUDIO_FOLLOW=0");
            if (!Prefs.chosenFpsCap(c, id)) lines.add("DM_FPS_LIMIT=30");
            summary = "CTR Nitro-Fueled (" + tierLabel + "): audio follow fix + 30 fps cap when not manually set";
        } else if ("01007300020FA000".equals(id) || "01007820196A6000".equals(id) || "01004A4010FEA000".equals(id)) {
            summary = "Bayonetta (" + tierLabel + "): Peanuts-supported memory guard";
        } else if (SMO_TITLE_ID.equals(id)) {
            summary = "Super Mario Odyssey (" + tierLabel + "): Mali detected" + (oomGuard ? " · shader memory guard" : " · no game-specific override");
        } else if ("0100152000022000".equals(id)) {
            summary = "Mario Kart 8 Deluxe (" + tierLabel + "): Mali detected" + (oomGuard ? " · shader memory guard" : " · no game-specific override");
        } else {
            summary = "Auto profile (" + tierLabel + "): supported memory guard only when RAM pressure requires it"
                    + (oomGuard ? " + Anti-OOM" : "");
        }
        return new Preset(chip, summary, Collections.unmodifiableList(lines));
    }

    private static boolean hasKey(List<String> env, String key) {
        String prefix = key + "=";
        for (String kv : env) {
            if (kv.startsWith(prefix)) return true;
        }
        return false;
    }

    static String applyEnv(Context c, String titleId, List<String> env) {
        if (!Prefs.autoTune(c)) return "[nxlaunch] Mali auto-profile: off (disabled in Settings)";
        MaliProfiles.refreshAsync(c);
        Preset p = forGame(c, titleId);
        if (p.chip.tier == Tier.NON_MALI) {
            return "[nxlaunch] Mali auto-profile: skipped (non-Mali GPU: " + p.chip.displayChip() + ")";
        }
        List<String> added = new ArrayList<>();
        String id = titleId == null ? "" : titleId.trim().toUpperCase(Locale.ROOT);
        // Priority: User env/GUI > Remote mali_profiles.json > Built-in SocAutoTune
        for (String kv : MaliProfiles.envFor(c, id, p.chip)) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = kv.substring(0, eq).trim();
            if (!hasKey(env, k)) {
                env.add(kv);
                added.add(kv + " [remote]");
            }
        }
        for (String kv : p.envLines) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = kv.substring(0, eq);
            if (!hasKey(env, k)) {
                env.add(kv);
                added.add(kv);
            }
        }
        List<String> effective = new ArrayList<>(added);
        // Peanuts enables file-backed shader pools by native default on phones below 9 GiB RAM.
        // Report this effective behavior without injecting a redundant env switch or overriding env.txt.
        if (!hasKey(env, "DM_MEM_FILEBACK") && p.chip.ramMb > 0 && p.chip.ramMb < 9 * 1024) {
            effective.add("DM_MEM_FILEBACK=1, DM_MEM_FILEBACK_KINDS=shader [native default]");
        }
        String state = !added.isEmpty() ? "applied" : !effective.isEmpty() ? "active (native default)" : "detected; no matching supported overrides";
        return "[nxlaunch] Mali auto-profile: " + state + " · " + p.chip.displayChip() + " [" + p.chip.tier.en + ", RAM " + p.chip.availMb + "/" + p.chip.ramMb + " MB] · "
                + p.summary + " · effective=[" + String.join(", ", effective) + "]";
    }

    static String toastText(Context c, String titleId) {
        if (!Prefs.autoTune(c)) return null;
        Preset p = forGame(c, titleId);
        if (p.envLines.isEmpty()) return null;
        return "Optimal profile applied (" + p.chip.displayChip() + "): " + p.summary;
    }

    static String cardTitle() {
        return "Detected Auto-Profile";
    }

    static String cardBody(Context c, String titleId) {
        if (!Prefs.autoTune(c)) return null;
        Preset p = forGame(c, titleId);
        if (p.envLines.isEmpty()) return null;
        return "Chip: " + p.chip.displayChip() + " (" + p.chip.tier.label() + ")\n"
                + p.summary + "\n"
                + "Your manual settings and env.txt always take priority.";
    }

    public static String gameSummary(Context c, String titleId) {
        if (!Prefs.autoTune(c)) return null;
        Preset p = forGame(c, titleId);
        if (p.envLines.isEmpty()) return null;
        return p.chip.displayChip() + "\n" + p.summary;
    }

    static String settingsSummary(Context c) {
        ChipInfo chip = detect(c);
        if (!Prefs.autoTune(c)) return "Off · using manual settings (" + chip.displayChip() + ")";
        if (chip.tier == Tier.NON_MALI) return "Standby · " + chip.displayChip();
        return "Active · " + chip.displayChip() + " [" + chip.tier.label() + "]";
    }

    /** Short GPU badge for Home UI (null if not Mali or detection has not completed yet). */
    public static String chipBadge(Context c) {
        if (!Prefs.autoTune(c)) return null;
        ChipInfo chip = detect(c);
        if (chip.tier == Tier.NON_MALI) return null;
        String g = chip.gpuName;
        if (g.isEmpty()) return "Mali";
        return g.length() > 24 ? g.substring(0, 24) : g;
    }

    /** Detailed device capability text for Settings or Readiness summary. */
    public static String chipDetails(Context c) {
        ChipInfo chip = detect(c);
        String ram = chip.ramMb > 0 ? chip.availMb + " / " + chip.ramMb + " MB" : "?";
        return chip.displayChip() + " · " + chip.tier.label() + " · RAM " + ram;
    }
}
