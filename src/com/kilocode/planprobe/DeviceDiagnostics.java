package com.kilocode.planprobe;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Reads root, Frida and device state without requiring the host bridge.
 *
 * <p>Everything here is best-effort: a locked-down phone may hide other
 * processes, so a negative process check is corroborated by a TCP probe and by
 * looking for the frida-server binary on disk.</p>
 */
public final class DeviceDiagnostics {
    private static final String[] SU_PATHS = {
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su", "/debug_ramdisk/su"
    };
    private static final String[] FRIDA_PATHS = {
            "/data/local/tmp/frida-server", "/system/bin/frida-server",
            "/system/xbin/frida-server", "/data/adb/frida-server"
    };
    private static final String[] ROOT_MANAGER_PACKAGES = {
            "com.topjohnwu.magisk", "me.weishu.kernelsu", "com.rifsxd.ksunext",
            "me.bmax.apatch", "io.github.huskydg.magisk"
    };

    public enum RootState {
        GRANTED("CONCEDIDO", 0xFF3DE0A0),
        SU_PRESENT("SU PRESENTE", 0xFFF5B84A),
        ABSENT("AUSENTE", 0xFFFF6B6B),
        UNKNOWN("INDEFINIDO", 0xFF7C90AC);

        public final String label;
        public final int color;

        RootState(String label, int color) {
            this.label = label;
            this.color = color;
        }
    }

    public enum FridaState {
        RUNNING("ONLINE", 0xFF3DE0A0),
        INSTALLED("PARADO", 0xFFF5B84A),
        ABSENT("AUSENTE", 0xFFFF6B6B),
        UNKNOWN("INDEFINIDO", 0xFF7C90AC);

        public final String label;
        public final int color;

        FridaState(String label, int color) {
            this.label = label;
            this.color = color;
        }
    }

    public static final class Report {
        public String manufacturer = "";
        public String model = "";
        public String device = "";
        public String android = "";
        public int sdk;
        public String abi = "";
        public boolean emulator;
        public String rootManager = "";
        public String suPath = "";
        public RootState root = RootState.UNKNOWN;
        public String rootDetail = "";
        public FridaState frida = FridaState.UNKNOWN;
        public String fridaPath = "";
        public String fridaDetail = "";
        public int fridaPort;
        public long checkedAt;

        public String deviceLine() {
            String name = (manufacturer + " " + model).trim();
            if (name.isEmpty()) name = device;
            return name + " · " + (emulator ? "emulador" : "físico") + " · API " + sdk;
        }

        public String toShareText() {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            StringBuilder sb = new StringBuilder();
            sb.append("Plan Probe — diagnóstico\n");
            sb.append("dispositivo: ").append(deviceLine()).append('\n');
            sb.append("android: ").append(android).append(" (API ").append(sdk).append(")\n");
            sb.append("abi: ").append(abi).append('\n');
            sb.append("root: ").append(root.label).append(" — ").append(rootDetail);
            if (!rootManager.isEmpty()) sb.append(" — ").append(rootManager);
            sb.append('\n');
            sb.append("frida: ").append(frida.label).append(" — ").append(fridaDetail).append('\n');
            if (!fridaPath.isEmpty()) sb.append("frida path: ").append(fridaPath).append('\n');
            if (fridaPort > 0) sb.append("frida port: ").append(fridaPort).append('\n');
            sb.append("verificado em: ").append(fmt.format(new Date(checkedAt))).append('\n');
            return sb.toString();
        }
    }

    private DeviceDiagnostics() {
    }

    public static Report inspect(Context context) {
        Report report = new Report();
        report.manufacturer = capitalize(Build.MANUFACTURER);
        report.model = Build.MODEL == null ? "" : Build.MODEL;
        report.device = Build.DEVICE == null ? "" : Build.DEVICE;
        report.android = Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE;
        report.sdk = Build.VERSION.SDK_INT;
        report.abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
        report.emulator = isEmulator();
        report.checkedAt = System.currentTimeMillis();

        detectRoot(context, report);
        detectFrida(report);
        return report;
    }

    /** Cheap check used by the five-second status poll. */
    public static FridaState quickFrida() {
        return quickFridaReport().frida;
    }

    public static Report quickFridaReport() {
        Report probe = new Report();
        detectFrida(probe);
        probe.checkedAt = System.currentTimeMillis();
        return probe;
    }

    public static boolean startFrida(Report report) {
        String path = report.fridaPath;
        if (path == null || path.isEmpty()) path = findFridaBinary();
        if (path == null || path.isEmpty()) {
            report.fridaDetail = "binário frida-server não encontrado";
            report.frida = FridaState.ABSENT;
            return false;
        }
        if (!isExecutable(path)) {
            shell(new String[]{"su", "-c", "chmod 0755 " + quote(path)}, 3000);
        }
        String command = quote(path) + " -D";
        shell(new String[]{"su", "-c", command}, 5000);
        for (int i = 0; i < 16; i++) {
            sleep(250);
            Report probe = new Report();
            detectFrida(probe);
            if (probe.frida == FridaState.RUNNING) {
                report.frida = FridaState.RUNNING;
                report.fridaPath = path;
                report.fridaPort = probe.fridaPort;
                report.fridaDetail = probe.fridaDetail;
                return true;
            }
        }
        report.frida = FridaState.INSTALLED;
        report.fridaDetail = "frida-server não subiu (root negado?)";
        return false;
    }

    private static void detectRoot(Context context, Report report) {
        String su = findSu();
        report.suPath = su == null ? "" : su;
        report.rootManager = detectRootManager(context);

        // Some managers (KernelSU, APatch) expose su through the package
        // instead of a world-readable path, so try the command even when the
        // binary lookup found nothing.
        String[] command = su != null
                ? new String[]{su, "-c", "id"}
                : new String[]{"su", "-c", "id"};
        ShellOut out = shell(command, 4500);
        if (out != null && out.output.contains("uid=0")) {
            report.root = RootState.GRANTED;
            report.rootDetail = "uid=0 confirmado";
            if (report.suPath.isEmpty()) report.suPath = "su (PATH)";
            return;
        }

        String debug = getProp("ro.debuggable");
        String tags = Build.TAGS == null ? "" : Build.TAGS;
        boolean testKeys = tags.contains("test-keys");
        if (su != null) {
            report.root = RootState.SU_PRESENT;
            report.rootDetail = "su encontrado, concessão não confirmada";
        } else if ("1".equals(debug) || testKeys) {
            report.root = RootState.SU_PRESENT;
            report.rootDetail = "build depurável" + (testKeys ? " / test-keys" : "");
        } else if (!report.rootManager.isEmpty()) {
            report.root = RootState.ABSENT;
            report.rootDetail = report.rootManager + " instalado, root não concedido a este app";
        } else {
            report.root = RootState.ABSENT;
            report.rootDetail = "nenhum binário su encontrado";
        }
    }

    private static void detectFrida(Report report) {
        String path = findFridaBinary();
        report.fridaPath = path == null ? "" : path;

        boolean process = processRunning("frida-server");
        int port = 0;
        if (portOpen(27042)) port = 27042;
        else if (portOpen(27043)) port = 27043;
        report.fridaPort = port;

        if (process || port > 0) {
            report.frida = FridaState.RUNNING;
            StringBuilder detail = new StringBuilder();
            detail.append(process ? "processo ativo" : "processo oculto");
            if (port > 0) detail.append(" · porta ").append(port);
            report.fridaDetail = detail.toString();
        } else if (path != null) {
            report.frida = FridaState.INSTALLED;
            report.fridaDetail = "binário presente, serviço parado";
        } else {
            report.frida = FridaState.ABSENT;
            report.fridaDetail = "frida-server não instalado no dispositivo";
        }
    }

    private static boolean processRunning(String name) {
        ShellOut out = shell(new String[]{"pidof", name}, 1800);
        if (out != null && out.exit == 0 && !out.output.trim().isEmpty()) return true;
        out = shell(new String[]{"ps", "-A"}, 2200);
        if (out != null && out.output.contains(name)) return true;
        out = shell(new String[]{"ps", "-e"}, 2200);
        return out != null && out.output.contains(name);
    }

    private static boolean portOpen(int port) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 250);
            return true;
        } catch (Exception ignored) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String findSu() {
        for (String path : SU_PATHS) {
            File file = new File(path);
            if (file.exists()) return path;
        }
        ShellOut which = shell(new String[]{"which", "su"}, 1500);
        if (which != null) {
            for (String line : which.output.split("\\s+")) {
                String clean = line.trim();
                if (clean.startsWith("/") && new File(clean).exists()) return clean;
            }
        }
        return null;
    }

    private static String findFridaBinary() {
        for (String path : FRIDA_PATHS) {
            if (new File(path).exists()) return path;
        }
        File dir = new File("/data/local/tmp");
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                String name = file.getName();
                if (name.startsWith("frida-server") && file.isFile()) return file.getAbsolutePath();
            }
        }
        return null;
    }

    private static String detectRootManager(Context context) {
        PackageManager pm = context.getPackageManager();
        for (String name : ROOT_MANAGER_PACKAGES) {
            try {
                pm.getPackageInfo(name, 0);
                if ("com.topjohnwu.magisk".equals(name) || name.contains("magisk")) return "Magisk";
                if (name.contains("kernelsu") || name.contains("ksunext")) return "KernelSU";
                if (name.contains("apatch")) return "APatch";
                return name;
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        if (new File("/data/adb/magisk").exists()) return "Magisk";
        if (new File("/data/adb/ksu").exists()) return "KernelSU";
        if (new File("/data/adb/ap").exists()) return "APatch";
        return "";
    }

    private static boolean isEmulator() {
        String fingerprint = Build.FINGERPRINT == null ? "" : Build.FINGERPRINT.toLowerCase(Locale.ROOT);
        String model = Build.MODEL == null ? "" : Build.MODEL.toLowerCase(Locale.ROOT);
        String hardware = Build.HARDWARE == null ? "" : Build.HARDWARE.toLowerCase(Locale.ROOT);
        String product = Build.PRODUCT == null ? "" : Build.PRODUCT.toLowerCase(Locale.ROOT);
        String combined = fingerprint + " " + model + " " + hardware + " " + product;
        String[] markers = {
                "generic", "emulator", "vbox", "goldfish", "ranchu", "sdk",
                "waydroid", "redroid", "genymotion", "bluestacks", "nox",
                "ldplayer", "memu", "mumu", "andy", "droid4x", "qemu"
        };
        for (String marker : markers) {
            if (combined.contains(marker)) return true;
        }
        return "1".equals(getProp("ro.kernel.qemu"));
    }

    private static String getProp(String key) {
        ShellOut out = shell(new String[]{"getprop", key}, 1500);
        return out == null ? "" : out.output.trim();
    }

    private static boolean isExecutable(String path) {
        ShellOut out = shell(new String[]{"test", "-x", path}, 1200);
        return out != null && out.exit == 0;
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String capitalize(String value) {
        if (value == null || value.isEmpty()) return "";
        if (value.length() == 1) return value.toUpperCase(Locale.ROOT);
        return value.substring(0, 1).toUpperCase(Locale.ROOT) + value.substring(1);
    }

    private static final class ShellOut {
        String output = "";
        int exit = -1;
    }

    private static ShellOut shell(String[] command, long timeoutMs) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            process = builder.start();
            final Process started = process;
            Thread killer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!started.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                            started.destroy();
                        }
                    } catch (InterruptedException e) {
                        started.destroy();
                    }
                }
            });
            killer.setDaemon(true);
            killer.start();

            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() < 65536) sb.append(line).append('\n');
                }
            }
            ShellOut out = new ShellOut();
            out.output = sb.toString();
            out.exit = process.waitFor();
            return out;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
