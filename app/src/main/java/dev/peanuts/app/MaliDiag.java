package dev.peanuts.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 1-click Mali technical diagnostics summary for community troubleshooting (Telegram / GitHub Issues).
 */
public final class MaliDiag {
    private MaliDiag() {}

    public static String buildReport(Context c) {
        SocAutoTune.ChipInfo chip = SocAutoTune.detect(c);
        StringBuilder sb = new StringBuilder();
        sb.append("=== Peanuts Native Mali Diagnostics ===\n");
        sb.append("App: ").append(BuildConfig.NX_PEANUTS_ID.isEmpty() ? BuildConfig.VERSION_NAME : BuildConfig.NX_PEANUTS_ID)
                .append(" (").append(BuildConfig.APPLICATION_ID).append(" v").append(BuildConfig.VERSION_CODE).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (Android ").append(Build.VERSION.RELEASE).append(", SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("SoC / GPU: ").append(chip.displayChip()).append(" [").append(chip.tier.en).append("]\n");
        if (chip.ramMb > 0) sb.append("RAM: ").append(chip.availMb).append(" MiB free / ").append(chip.ramMb).append(" MiB total\n");
        sb.append("Auto-Opt: ").append(Prefs.autoTune(c) ? "ON" : "OFF")
                .append(" | Profiles: ").append(MaliProfiles.statusSummary(c)).append('\n');

        File ext = c.getExternalFilesDir(null);
        File logsDir = ext != null ? new File(ext, "logs") : null;
        File newest = newestLog(logsDir);
        if (newest == null) {
            sb.append("Latest log: none found\n");
            return sb.toString();
        }
        sb.append("Latest log: ").append(newest.getName()).append('\n');
        try {
            List<String> lines = Files.readAllLines(newest.toPath(), StandardCharsets.UTF_8);
            String driver = null, bcLine = null, lastPace = null, lastScreen = null;
            List<String> reds = new ArrayList<>();
            for (String line : lines) {
                if (line.contains("[vk] driver:")) driver = line.trim();
                else if (line.contains("BC1-BC7 GPU texture formats")) bcLine = line.trim();
                else if (line.contains("[vk] pace up to")) lastPace = line.trim();
                else if (line.contains("[nvn] on-screen up to")) lastScreen = line.trim();
                else if (line.contains("[RED]") || line.contains("VK_ERROR")) {
                    if (reds.size() >= 5) reds.remove(0);
                    reds.add(line.trim());
                }
            }
            if (driver != null) sb.append(driver).append('\n');
            if (bcLine != null) sb.append(bcLine).append('\n');
            if (lastPace != null) sb.append(lastPace).append('\n');
            if (lastScreen != null) sb.append(lastScreen).append('\n');
            if (!reds.isEmpty()) {
                sb.append("Last errors (" + reds.size() + "):\n");
                for (String r : reds) sb.append("  ").append(r).append('\n');
            } else {
                sb.append("Errors ([RED]/VK_ERROR): none\n");
            }
        } catch (IOException | SecurityException e) {
            sb.append("Could not read log: ").append(e.getMessage()).append('\n');
        }
        return sb.toString();
    }

    private static File newestLog(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] list = dir.listFiles((d, n) -> n.endsWith(".log"));
        if (list == null || list.length == 0) return null;
        Arrays.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return list[0];
    }

    public static void copyToClipboard(Activity a) {
        if (a == null || a.isFinishing()) return;
        String txt = buildReport(a);
        ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Peanuts Mali Diagnostics", txt));
        Toast.makeText(a, I18n.t("Mali diagnostics copied to clipboard", "Diagnóstico Mali copiado al portapapeles"), Toast.LENGTH_SHORT).show();
    }
}
