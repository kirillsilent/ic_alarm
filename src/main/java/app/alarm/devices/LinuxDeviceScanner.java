package app.alarm.devices;

import javax.inject.Singleton;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Singleton
public class LinuxDeviceScanner implements DeviceScanner {

    @Override
    public DeviceScanResult scan() {
        DeviceScanResult out = new DeviceScanResult();
        out.setCameras(scanVideo());
        out.setMicrophones(scanAlsaCapture());
        out.setSpeakers(scanAlsaPlayback());
        return out;
    }

    /**
     * Сканирование V4L2-камер. Для Pi Camera v2 (CSI) на Bookworm:
     * - /dev/video0 (unicam) — сырой вход, часто не передаёт в Linphone
     * - /dev/video14 и др. (bcm2835-isp) — обработанный ISP-вывод, работает лучше
     * Приоритет: ISP (video14,13,15,16), затем unicam (video0).
     */
    private List<DeviceOption> scanVideo() {
        List<DeviceOption> list = new ArrayList<>();
        // Показываем максимум 2 понятные камеры: встроенная + USB (если есть),
        // без технических video-нод codec/output/stats.
        List<DeviceOption> candidates = new ArrayList<>();
        for (int i = 0; i <= 64; i++) {
            String node = "video" + i;
            Path p = Path.of("/dev", node);
            if (!Files.exists(p)) continue;
            String label = readVideoName(node).orElse("Camera");
            if (!isRealCameraLabel(label)) continue;
            String id = "/dev/" + node;
            candidates.add(new DeviceOption(id, label + " (" + id + ")"));
        }

        DeviceOption builtIn = null;
        DeviceOption usb = null;
        DeviceOption builtInPreferred = null;
        for (DeviceOption c : candidates) {
            if (builtInPreferred == null && "/dev/video14".equals(c.getId())) {
                builtInPreferred = c;
            }
            String lower = c.getLabel().toLowerCase();
            if (builtIn == null && isBuiltInCameraLabel(lower)) builtIn = c;
            if (usb == null && isUsbCameraLabel(lower)) usb = c;
        }
        if (builtInPreferred != null) builtIn = builtInPreferred;

        if (builtIn != null) list.add(builtIn);
        if (usb != null && (builtIn == null || !safeEq(usb.getId(), builtIn.getId()))) list.add(usb);
        if (list.isEmpty() && !candidates.isEmpty()) list.add(candidates.get(0));
        return list;
    }

    private static boolean isRealCameraLabel(String label) {
        String low = (label == null ? "" : label.trim().toLowerCase());
        if (low.isEmpty()) return false;
        if (low.contains("codec") || low.contains("decode") || low.contains("encode")
                || low.contains("image_fx") || low.contains("stats") || low.contains("output")) {
            return false;
        }
        return low.contains("capture") || low.contains("camera") || low.contains("unicam")
                || low.contains("usb") || low.contains("uvc");
    }

    private static boolean isBuiltInCameraLabel(String low) {
        return low.contains("bcm2835") || low.contains("unicam") || low.contains("capture");
    }

    private static boolean isUsbCameraLabel(String low) {
        return low.contains("usb") || low.contains("uvc");
    }

    private Optional<String> readVideoName(String videoNodeName) {
        // Raspberry Pi / Linux usually exposes a friendly name here:
        // /sys/class/video4linux/video0/name
        Path name = Path.of("/sys/class/video4linux", videoNodeName, "name");
        try {
            if (Files.exists(name)) {
                String s = Files.readString(name, StandardCharsets.UTF_8).trim();
                if (!s.isEmpty()) return Optional.of(s);
            }
        } catch (IOException ignored) {
        }
        return Optional.empty();
    }

    private static final String[] ARECORD_CMD = new String[]{"arecord", "/usr/bin/arecord"};
    private static final String[] APLAY_CMD = new String[]{"aplay", "/usr/bin/aplay"};

    private List<DeviceOption> scanAlsaCapture() {
        List<DeviceOption> list = new ArrayList<>();
        list.add(new DeviceOption("default", "default (ALSA)"));

        String out = runAlsaList(ARECORD_CMD, "-l");
        List<DeviceOption> hw = parseAlsaList(out);
        if (hw.isEmpty()) {
            hw = parseProcAsound(true);
        }
        list.addAll(hw);
        dedupeById(list);
        return list;
    }

    private List<DeviceOption> scanAlsaPlayback() {
        List<DeviceOption> list = new ArrayList<>();
        list.add(new DeviceOption("default", "default (ALSA)"));

        String out = runAlsaList(APLAY_CMD, "-l");
        List<DeviceOption> hw = parseAlsaList(out);
        if (hw.isEmpty()) {
            hw = parseProcAsound(false);
        }
        list.addAll(hw);
        dedupeById(list);
        return list;
    }

    /** Пробуем arecord/aplay по очереди (в PATH и /usr/bin), т.к. из systemd PATH может быть ограничен. */
    private String runAlsaList(String[] candidates, String arg) {
        for (String exe : candidates) {
            if (!exe.contains("/") && !existsOnPath(exe)) continue;
            String out = run(Duration.ofSeconds(2), exe, arg);
            if (out != null && !out.isBlank() && (out.contains("card ") || out.contains("****"))) return out;
        }
        return "";
    }

    private static void dedupeById(List<DeviceOption> list) {
        List<DeviceOption> out = new ArrayList<>();
        for (DeviceOption o : list) {
            boolean exists = false;
            for (DeviceOption e : out) {
                if (safeEq(e.getId(), o.getId())) {
                    exists = true;
                    break;
                }
            }
            if (!exists) out.add(o);
        }
        list.clear();
        list.addAll(out);
    }

    private static boolean safeEq(String a, String b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        return a.equals(b);
    }

    private List<DeviceOption> parseAlsaList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        // Example:
        // card 1: Device [USB Audio Device], device 0: USB Audio [USB Audio]
        Pattern p = Pattern.compile("^card\\s+(\\d+):\\s*([^\\[]+)\\[([^\\]]+)\\],\\s*device\\s+(\\d+):\\s*([^\\[]+)\\[([^\\]]+)\\].*$");
        List<DeviceOption> out = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            Matcher m = p.matcher(line.trim());
            if (!m.matches()) continue;
            String card = m.group(1);
            String cardLabel = m.group(3).trim();
            String dev = m.group(4);
            String devLabel = m.group(6).trim();
            String id = "hw:" + card + "," + dev;
            String label = cardLabel + " / " + devLabel + " (" + id + ")";
            out.add(new DeviceOption(id, label));
        }
        return out;
    }

    private List<DeviceOption> parseProcAsound(boolean wantCapture) {
        Path pcm = Path.of("/proc/asound/pcm");
        if (!Files.exists(pcm)) return List.of();

        Pattern head = Pattern.compile("^(\\d+)-(\\d+):\\s*(.+?)\\s*:\\s*(.+?)\\s*:\\s*(.*)$");
        List<DeviceOption> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(pcm, StandardCharsets.UTF_8)) {
                Matcher m = head.matcher(line.trim());
                if (!m.matches()) continue;
                String card = m.group(1);
                String dev = m.group(2);
                String title = m.group(3).trim();
                String caps = m.group(5).toLowerCase();
                boolean hasCapture = caps.contains("capture");
                boolean hasPlayback = caps.contains("playback");
                if (wantCapture && !hasCapture) continue;
                if (!wantCapture && !hasPlayback) continue;
                String id = "hw:" + card + "," + dev;
                out.add(new DeviceOption(id, title + " (" + id + ")"));
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private String runIfExists(String exe, String arg) {
        if (!existsOnPath(exe)) return "";
        return run(Duration.ofSeconds(2), exe, arg);
    }

    private boolean existsOnPath(String exe) {
        // use 'sh -lc command -v' to respect PATH on target system
        String out = run(Duration.ofSeconds(1), "sh", "-lc", "command -v " + exe + " >/dev/null 2>&1 && echo OK || echo NO");
        return out != null && out.contains("OK");
    }

    private String run(Duration timeout, String... cmd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        try {
            Process p = pb.start();
            String out;
            try (InputStream is = p.getInputStream()) {
                out = readAll(is);
            }
            boolean finished = p.waitFor(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                return "";
            }
            if (p.exitValue() != 0) return "";
            return out == null ? "" : out;
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = is.read(buf)) >= 0) {
            bos.write(buf, 0, r);
        }
        return bos.toString(StandardCharsets.UTF_8);
    }
}

