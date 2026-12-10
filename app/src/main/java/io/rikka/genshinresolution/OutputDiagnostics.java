package io.rikka.genshinresolution;

import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.system.Os;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

final class OutputDiagnostics {
    static final String ACTION = "captureOutput";
    static final int DURATION_SECONDS = 30;
    private static final long SAMPLE_INTERVAL_MS = 2_500;
    private static final int MAX_UNITY_LINES = 40;
    private static final int MAX_SURFACE_SAMPLES = 8;

    private OutputDiagnostics() {}

    static String collect(String game, String user, int gameUid) throws Exception {
        StringBuilder report = new StringBuilder("Output diagnostics\n")
                .append("Started: ").append(Instant.now()).append('\n')
                .append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
                .append("Android: ").append(Build.VERSION.RELEASE).append(" / ").append(Build.DISPLAY).append('\n')
                .append("Game: ").append(game).append('\n')
                .append("Worker: ").append(Os.getuid() == 0 ? "root" : "shell");
        try {
            section(report, "Display", GradeWorker.command("wm", "size"));
        } catch (IOException e) {
            section(report, "Display", e.toString());
        }
        try {
            // Ordinary status reads can reclaim unused patch copies. Reporting should
            // observe the installed values without modifying the game's mount or files.
            section(report, "Installed Backbuffer settings", OutputBudget72.inspect(game, user).toString(2));
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            section(report, "Installed Backbuffer settings", e.toString());
        }

        startGame(game, user);
        long started = SystemClock.elapsedRealtime();
        long deadline = started + DURATION_SECONDS * 1_000L;
        Set<String> unity = new LinkedHashSet<>();
        Set<String> surfaces = new LinkedHashSet<>();
        String unityError = "";
        String surfaceError = "";
        String lastSurface = "";
        do {
            try {
                String surface = surfaceGeometry(game);
                if (!surface.isEmpty() && !surface.equals(lastSurface)) {
                    long seconds = (SystemClock.elapsedRealtime() - started) / 1_000;
                    addRecent(surfaces, "+" + seconds + " s\n" + surface, MAX_SURFACE_SAMPLES);
                    lastSurface = surface;
                }
            } catch (IOException e) {
                surfaceError = e.toString();
            }
            try {
                for (String pid : UnityOutput.gamePids(game, gameUid)) {
                    for (String line : UnityOutput.runtimeLog(pid, MAX_UNITY_LINES).split("\\R")) {
                        if (!line.trim().isEmpty()) addRecent(unity, line, MAX_UNITY_LINES);
                    }
                }
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                unityError = e.toString();
            }
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            Thread.sleep(Math.min(SAMPLE_INTERVAL_MS, remaining));
        } while (SystemClock.elapsedRealtime() < deadline);

        section(report, "Unity Backbuffer / swapchain",
                unity.isEmpty() ? "No matching lines for the selected game process." : String.join("\n", unity));
        if (!unityError.isEmpty()) section(report, "Unity capture error", unityError);
        section(report, "SurfaceFlinger game layers",
                surfaces.isEmpty() ? "No game-layer geometry reported by this device." : String.join("\n\n", surfaces));
        if (!surfaceError.isEmpty()) section(report, "SurfaceFlinger capture error", surfaceError);
        return report.toString();
    }

    private static void startGame(String game, String user) throws Exception {
        String listing = GradeWorker.command("timeout", "8", "cmd", "package", "resolve-activity",
                "--brief", "--user", user, "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-p", game);
        String component = null;
        for (String line : listing.split("\\R")) {
            if (line.startsWith(game + "/")) {
                component = line;
                break;
            }
        }
        if (component == null) throw new IOException("找不到原神的启动入口");

        // Launcher activities commonly declare LAUNCHER without DEFAULT. Resolve
        // the component first, as launchers do, before asking ActivityManager to start it.
        int flags = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED;
        String output = GradeWorker.command("timeout", "10", "am", "start", "--user", user,
                "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-n", component,
                "-f", Integer.toString(flags));
        // On some builds am prints an error even when the shell command exits zero.
        if (output.contains("Error:")) throw new IOException("无法打开原神：" + output);
    }

    private static String surfaceGeometry(String game) throws Exception {
        // The foreground game layer can disappear when the user returns to the
        // assistant. Sample the live composition and retain only its geometry,
        // excluding unrelated layers, buffer handles and compositor addresses.
        return GradeWorker.command("sh", "-c", """
                set -o pipefail
                dumpsys -t 3 SurfaceFlinger | awk -v game="$1" '
                    /^[[:space:]]*- Output Layer / {
                        selected = index($0, game "/") > 0
                        layer = $0
                        sub(/^[^(]*[(]/, "", layer)
                        sub(/[)]$/, "", layer)
                        next
                    }
                    selected && /displayFrame=|sourceCrop=|bufferTransform=/ {
                        geometry = ""
                        if (match($0, /displayFrame=\\[[^]]*\\]/))
                            geometry = substr($0, RSTART, RLENGTH)
                        if (match($0, /sourceCrop=\\[[^]]*\\]/))
                            geometry = geometry " " substr($0, RSTART, RLENGTH)
                        if (match($0, /bufferTransform=[^[:space:]]+/))
                            geometry = geometry " " substr($0, RSTART, RLENGTH)
                        if (geometry != "" && count++ < 8) print layer ": " geometry
                    }
                '
                """, "surface-geometry", game);
    }

    private static void addRecent(Set<String> samples, String sample, int limit) {
        if (samples.add(sample) && samples.size() > limit) samples.remove(samples.iterator().next());
    }

    private static void section(StringBuilder report, String title, String content) {
        report.append("\n\n[").append(title).append("]\n").append(content);
    }
}
