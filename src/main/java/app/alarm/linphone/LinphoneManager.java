package app.alarm.linphone;

import app.alarm.model.DeviceConfig;
import app.alarm.store.ConfigStore;
import io.micronaut.context.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Singleton;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Singleton
public class LinphoneManager {
    private static final Logger log = LoggerFactory.getLogger(LinphoneManager.class);

    private static final Pattern INDEXED_LINE = Pattern.compile("^(\\d+)\\s*:\\s*(.+)$");
    private static final Pattern DEV_VIDEO = Pattern.compile("(/dev/video\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Path SYS_VIDEO0_NAME = Path.of("/sys/class/video4linux/video0/name");

    private boolean daemonReady = false;
    /** Protects from concurrent daemon init attempts. Guarded by {@link LinphoneLock#LOCK}. */
    private boolean daemonStarting = false;

    private final Path linphonercPath;
    private final int sipUdpPort;
    private final int sipTcpPort;
    private final Integer debugLevel;
    private final Path logFile;
    /** Playback gain in dB (linphonerc [sound] playback_gain_db). Used when not set in app config. */
    private final double defaultPlaybackGainDb;
    /** Включить видеозвонки (linphonec -V и auto_answer_with_video в linphonerc). */
    private final boolean videoEnabled;
    /** Pi Camera: запускать через libcamerify (libcamera-v4l2) для V4L2-совместимости. */
    private final boolean useLibcamerify;
    private final ConfigStore store;

    public LinphoneManager(
            @Value("${linphone.config-path:}") String configPath,
            @Value("${linphone.sip.udp-port:5070}") int sipUdpPort,
            @Value("${linphone.sip.tcp-port:0}") int sipTcpPort,
            @Value("${linphone.debug-level:}") String debugLevel,
            @Value("${linphone.log-file:}") String logFile,
            @Value("${linphone.playback-gain-db:6}") double defaultPlaybackGainDb,
            @Value("${linphone.video-enabled:true}") boolean videoEnabled,
            @Value("${linphone.use-libcamerify:false}") boolean useLibcamerify,
            ConfigStore store
    ) {
        this.sipUdpPort = sipUdpPort;
        this.sipTcpPort = sipTcpPort;
        this.debugLevel = parseIntOrNull(debugLevel);
        this.logFile = (logFile == null || logFile.isBlank()) ? null : Paths.get(logFile.trim());
        this.defaultPlaybackGainDb = defaultPlaybackGainDb;
        this.videoEnabled = videoEnabled;
        this.useLibcamerify = useLibcamerify;
        this.store = store;

        if (configPath != null && !configPath.isBlank()) {
            this.linphonercPath = Paths.get(configPath.trim());
        } else {
            String home = System.getProperty("user.home");
            this.linphonercPath = Paths.get(home == null ? "." : home, ".linphonerc-project");
        }
    }

    public LinphoneStatus status() {
        String path = which("linphonecsh").orElse(null);
        if (path == null) {
            return new LinphoneStatus(false, null, null);
        }
        String version = safeRun("linphonec", "-v").out;
        if (version != null) {
            version = version.replaceAll("\\s+", " ").trim();
        }
        return new LinphoneStatus(true, path, version);
    }

    public LinphoneDevices listDevices() {
        // IMPORTANT: UI needs this endpoint to be fast.
        // Do NOT block waiting for linphone daemon pipe here.
        // If daemon is not ready, return empty lists; ApiV2Controller will merge OS scan results.
        synchronized (LinphoneLock.LOCK) {
            LinphoneDevices d = new LinphoneDevices();
            d.setSoundcards(parseIndexed(genericNoEnsure("soundcard list")));
            d.setWebcams(parseIndexed(genericNoEnsure("webcam list")));
            return d;
        }
    }

    public LinphoneApplyResult apply(DeviceConfig cfg) {
        return apply(cfg, false);
    }

    /**
     * @param fromDaemonStart true при вызове из ensureDaemon() после init — не делать рестарт по видео (иначе цикл).
     */
    private LinphoneApplyResult apply(DeviceConfig cfg, boolean fromDaemonStart) {
        LinphoneStatus st = status();
        if (!st.isInstalled()) {
            return LinphoneApplyResult.fail("linphonecsh not installed");
        }

        String camera = trim(cfg == null ? null : cfg.getCamera());
        String mic = trim(cfg == null ? null : cfg.getMicrophone());
        String spk = trim(cfg == null ? null : cfg.getSpeaker());

        // Если меняем видео-настройки извне (UI/API) — перезапуск. Но не из ensureDaemon().
        if (!fromDaemonStart && videoEnabled && camera != null) {
            synchronized (LinphoneLock.LOCK) {
                safeRun("linphonecsh", "exit");
                safeRun("pkill", "-9", "linphonec");
                daemonReady = false;
            }
            ensureDaemon();
            // после рестарта — применим устройства (без повторного рестарта)
            return apply(cfg, true);
        }

        ensureDaemon();

        synchronized (LinphoneLock.LOCK) {
            if (!daemonReady) {
                // If daemon failed to start (pipe not ready), do not attempt device matching:
                // it will produce misleading "not found" errors.
                return LinphoneApplyResult.fail("linphone daemon not ready");
            }
            List<IndexedDevice> soundcards = parseIndexed(generic("soundcard list"));
            List<IndexedDevice> webcams = parseIndexed(generic("webcam list"));

            StringBuilder msg = new StringBuilder();
            boolean ok = true;

            if (mic != null) {
                Integer idx = findBestIndex(soundcards, mic);
                if (idx == null) {
                    ok = false;
                    msg.append("mic not found: ").append(mic).append("; ");
                } else {
                    CmdResult r = safeRun("linphonecsh", "soundcard", "capture", String.valueOf(idx));
                    if (!r.ok) ok = false;
                    msg.append("mic=").append(idx).append("; ");
                }
            }

            if (spk != null) {
                Integer idx = findBestIndex(soundcards, spk);
                if (idx == null) {
                    ok = false;
                    msg.append("speaker not found: ").append(spk).append("; ");
                } else {
                    CmdResult r1 = safeRun("linphonecsh", "soundcard", "playback", String.valueOf(idx));
                    CmdResult r2 = safeRun("linphonecsh", "soundcard", "ring", String.valueOf(idx));
                    if (!r1.ok || !r2.ok) ok = false;
                    msg.append("speaker=").append(idx).append("; ");
                }
            }

            if (camera != null) {
                Optional<Integer> camIdxOpt = resolveCameraIndex(webcams, camera);
                if (camIdxOpt.isPresent()) {
                    int camIdx = camIdxOpt.get();
                    CmdResult r = safeRun("linphonecsh", "generic", "webcam use " + camIdx);
                    if (!r.ok) ok = false;
                    msg.append("camera=").append(camIdx).append("; ");
                } else if (DEV_VIDEO.matcher(camera).find()) {
                    // Устройство вне webcam list (напр. /dev/video14 на Pi) — задаётся через device= в linphonerc
                    msg.append("camera=").append(camera).append(" (via config); ");
                } else {
                    log.warn("No webcam found for: {}, skipping webcam use", camera);
                    msg.append("camera=").append(camera).append(" (not in list); ");
                }
            }

            if (videoEnabled) ensureVideoEnabledRuntime();

            if (msg.length() == 0) {
                return LinphoneApplyResult.ok("no devices configured");
            }
            return ok ? LinphoneApplyResult.ok(msg.toString().trim()) : LinphoneApplyResult.fail(msg.toString().trim());
        }
    }

    public void ensureDaemon() {
        LinphoneStatus st = status();
        if (!st.isInstalled()) return;

        // Decide under lock whether we need to start.
        synchronized (LinphoneLock.LOCK) {
            if (daemonReady) return;
            if (daemonStarting) return;
            daemonStarting = true;
        }

        boolean ready = false;
        try {
            // 1) init daemon
            CmdResult init = initDaemon();
            if (!init.ok) {
                log.warn("linphone init failed: {}", init.out);
            }
            if (!init.ok) {
                safeRun("linphonecsh", "exit");
                init = initDaemon();
                if (!init.ok) {
                    log.warn("linphone init retry failed: {}", init.out);
                }
            }
            if (!init.ok) {
                ready = false;
                return;
            }

            // 2) wait until linphonecsh can connect to the pipe
            ready = waitPipeReady(9000);
            if (!ready) {
                log.warn("linphone pipe not ready after init (waiting)");
                // One retry: sometimes pipe becomes available only after a second init.
                safeRun("linphonecsh", "exit");
                init = initDaemon();
                if (!init.ok) {
                    log.warn("linphone init after pipe-wait failed: {}", init.out);
                }
                ready = init.ok && waitPipeReady(9000);
                if (!ready) {
                    log.warn("linphone pipe still not ready after retry");
                }
            }
        } finally {
            synchronized (LinphoneLock.LOCK) {
                daemonReady = ready;
                daemonStarting = false;
            }
        }

        if (!ready) return;

        // 3) apply saved devices after daemon is actually reachable
        synchronized (LinphoneLock.LOCK) {
            try {
                DeviceConfig dev = store.load().getDevices();
                if (dev != null) apply(dev, true);
            } catch (Exception e) {
                log.debug("apply saved devices after daemon start: {}", e.getMessage());
            }
            if (videoEnabled) ensureVideoEnabledRuntime();
        }
    }

    /**
     * Wait until linphonecsh can connect to the daemon pipe.
     * We avoid a fixed sleep because on Raspberry Pi the pipe can become ready with jitter.
     */
    private boolean waitPipeReady(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            CmdResult r = safeRun("linphonecsh", "status", "register");
            String out = r.out == null ? "" : r.out;
            if (r.ok && !out.contains("Failed to connect pipe")) {
                return true;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /**
     * Разрешает строку camera в индекс webcam для Linphone.
     * Для "обычных" строк делает fallback на первую камеру.
     * Для явного /dev/videoX, которого нет в webcam list, возвращает empty,
     * чтобы не перебивать linphonerc [video] device=V4L2: /dev/videoX.
     * Bookworm + PiCam: Linphone показывает "V4L2: /dev/video0", а libcamera может передать
     * "unicam-image (/dev/video0)" или "/dev/video14" — ищем по подстроке.
     */
    private static Optional<Integer> resolveCameraIndex(List<IndexedDevice> webcams, String camera) {
        if (webcams == null || webcams.isEmpty()) return Optional.empty();
        if (camera == null || camera.trim().isEmpty()) return Optional.of(webcams.get(0).getIndex());

        String c = camera.trim().toLowerCase();

        // если "0", "1", и т.д.
        if (c.matches("^\\d+$")) {
            int idx = Integer.parseInt(c);
            for (IndexedDevice d : webcams) {
                if (d.getIndex() == idx) return Optional.of(idx);
            }
            return Optional.empty();
        }

        // если "/dev/videoX"
        Matcher m = DEV_VIDEO.matcher(c);
        if (m.find()) {
            String dev = m.group(1).toLowerCase();
            for (IndexedDevice d : webcams) {
                String name = (d.getName() == null ? "" : d.getName()).toLowerCase();
                if (name.contains(dev) || name.contains(dev.replace("/dev/", ""))) {
                    return Optional.of(d.getIndex());
                }
            }
            // Явно указали /dev/videoX, но его нет в webcam list (напр. v4l2loopback /dev/video40).
            // Не делаем fallback на первую камеру, иначе linphonecsh "webcam use 0" может перебить device=.
            return Optional.empty();
        }

        // fuzzy — подстрока в имени
        for (IndexedDevice d : webcams) {
            String name = (d.getName() == null ? "" : d.getName()).toLowerCase();
            if (name.contains(c)) return Optional.of(d.getIndex());
        }

        // fallback — первая камера
        return Optional.of(webcams.get(0).getIndex());
    }

    /** linphonec 5.x: (опционально) webcam use <index> + camera on. */
    private void ensureVideoEnabledRuntime() {
        // Ensure daemon without holding LinphoneLock (may wait for pipe).
        ensureDaemon();
        synchronized (LinphoneLock.LOCK) {
            if (!daemonReady) return;
        }

        List<IndexedDevice> webcams;
        synchronized (LinphoneLock.LOCK) {
            webcams = parseIndexed(generic("webcam list"));
        }
        if (webcams.isEmpty()) return;

        String camera = null;
        try {
            DeviceConfig dev = store.load().getDevices();
            if (dev != null) camera = trim(dev.getCamera());
        } catch (Exception ignored) { }

        Optional<Integer> camIdxOpt = resolveCameraIndex(webcams, camera);

        synchronized (LinphoneLock.LOCK) {
            if (camIdxOpt.isPresent()) {
                safeRun("linphonecsh", "generic", "webcam use " + camIdxOpt.get());
            }
            safeRun("linphonecsh", "generic", "camera on");
        }
    }

    public void stopDaemon() {
        synchronized (LinphoneLock.LOCK) {
            safeRun("linphonecsh", "exit");
            safeRun("pkill", "-9", "linphonec");
            daemonReady = false;
        }
    }

    private CmdResult initDaemon() {
        ensureLinphonerc();
        List<String> cmd = new ArrayList<>();
        if (shouldUseLibcamerify()) {
            cmd.add("libcamerify");
        }
        cmd.add("linphonecsh");
        cmd.add("init");
        cmd.add("-c");
        cmd.add(linphonercPath.toString());
        if (videoEnabled) {
            cmd.add("-V");
            cmd.add("-C");
        }
        if (debugLevel != null) {
            cmd.add("-d");
            cmd.add(String.valueOf(debugLevel));
        }
        if (logFile != null) {
            try {
                Path parent = logFile.getParent();
                if (parent != null) Files.createDirectories(parent);
            } catch (Exception ignored) { }
            cmd.add("-l");
            cmd.add(logFile.toString());
        }
        return safeRun(cmd.toArray(new String[0]));
    }

    /**
     * libcamera → V4L2 compatibility → Linphone:
     * запускаем демон linphonec под libcamerify (LD_PRELOAD v4l2-compat),
     * чтобы CSI-камера (unicam) работала в V4L2 приложениях.
     */
    private boolean shouldUseLibcamerify() {
        if (!videoEnabled) return false;
        if (useLibcamerify) return which("libcamerify").isPresent();

        // If user explicitly selected a V4L2 device node that is NOT /dev/video0 (e.g. v4l2loopback /dev/video40),
        // do not auto-enable libcamerify: it is meant to bridge CSI/libcamera to V4L2 apps, not for loopback feeds.
        try {
            DeviceConfig dev = store.load().getDevices();
            String cam = dev == null ? null : trim(dev.getCamera());
            String devNode = extractDevVideo(cam);
            if (devNode != null && !devNode.endsWith("video0")) {
                return false;
            }
        } catch (Exception ignored) { }
        // auto: включаем на Raspberry Pi, когда виден unicam (video0/name содержит "unicam")
        if (!which("libcamerify").isPresent()) return false;
        try {
            if (Files.exists(SYS_VIDEO0_NAME)) {
                String n = Files.readString(SYS_VIDEO0_NAME, StandardCharsets.UTF_8).trim().toLowerCase();
                return n.contains("unicam");
            }
        } catch (Exception ignored) { }
        return false;
    }

    private void ensureLinphonerc() {
        try {
            Path parent = linphonercPath.getParent();
            if (parent != null) Files.createDirectories(parent);

            String home = System.getProperty("user.home");
            if (home != null && !home.isBlank()) {
                Files.createDirectories(Paths.get(home, ".local", "share", "linphone"));
            }

            double gainDb = defaultPlaybackGainDb;
            String cameraDevice = null;
            try {
                DeviceConfig dev = store.load().getDevices();
                if (dev != null) {
                    if (dev.getPlaybackGainDb() != null) gainDb = dev.getPlaybackGainDb();
                    String cam = trim(dev.getCamera());
                    if (cam != null && !cam.isEmpty()) cameraDevice = cam;
                }
            } catch (Exception ignored) { }

            StringBuilder content = new StringBuilder()
                    .append("[sip]\n")
                    .append("sip_udp_port=").append(sipUdpPort).append("\n")
                    .append("sip_tcp_port=").append(sipTcpPort).append("\n")
                    .append("[ui]\n")
                    .append("auto_answer=1\n")
                    .append("auto_answer_delay=0\n");
            if (videoEnabled) content.append("auto_answer_with_video=1\n");

            content.append("[sound]\n")
                    .append("playback_gain_db=").append(String.format("%.6f", gainDb)).append("\n");

            if (videoEnabled) {
                content.append("[video]\n")
                        .append("enabled=1\n")
                        .append("capture=1\n")
                        .append("display=0\n")
                        .append("show_local=0\n");
                // Linphone ожидает "V4L2: /dev/videoX". Из UI/linphone list могут прийти строки вида:
                // "V4L2: /dev/video0" или "unicam-image (/dev/video0)" — вытащим /dev/videoX.
                String devNode = extractDevVideo(cameraDevice);
                if (devNode != null) {
                    content.append("device=V4L2: ").append(devNode).append("\n");
                }
                content.append("[video_codec_0]\n")
                        .append("mime=H264\n")
                        .append("rate=90000\n")
                        .append("enabled=1\n")
                        .append("recv_fmtp=profile-level-id=42801F\n")
                        .append("[video_codec_1]\n")
                        .append("mime=VP8\n")
                        .append("rate=90000\n")
                        .append("enabled=1\n");
            }

            String contentStr = content.toString();

            String current = null;
            if (Files.exists(linphonercPath)) {
                current = Files.readString(linphonercPath, StandardCharsets.UTF_8);
            }
            if (current == null || !normalize(current).equals(normalize(contentStr))) {
                Files.writeString(linphonercPath, contentStr, StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            log.debug("failed to ensure linphonerc at {}: {}", linphonercPath, e.getMessage());
        }
    }

    private static String extractDevVideo(String s) {
        if (s == null || s.isBlank()) return null;
        Matcher m = DEV_VIDEO.matcher(s);
        return m.find() ? m.group(1) : null;
    }

    private static String normalize(String s) {
        if (s == null) return "";
        return s.replace("\r\n", "\n").trim();
    }

    private static Integer parseIntOrNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        try {
            return Integer.parseInt(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Run linphonecsh generic command.
     * IMPORTANT: this method must NOT try to start/restart the daemon.
     * Starting the daemon may involve waiting for the pipe and MUST happen outside {@link LinphoneLock#LOCK},
     * otherwise API endpoints can deadlock/time out.
     */
    private String generic(String cmd) {
        CmdResult r = safeRun("linphonecsh", "generic", cmd);
        return r.out == null ? "" : r.out;
    }

    /** Backward-compatible alias for old call sites. */
    private String genericNoEnsure(String cmd) {
        return generic(cmd);
    }

    /** Авто-ответ при входящем */
    public void answerIncomingIfAny() {
        if (!status().isInstalled()) return;
        // Don't attempt daemon start while holding LinphoneLock (may wait for pipe).
        ensureDaemon();
        synchronized (LinphoneLock.LOCK) {
            if (!daemonReady) return;
            String calls = generic("calls");
            if (calls == null) return;
            String lower = calls.toLowerCase();
            if (lower.contains("incoming") || lower.contains("ringing")) {
                safeRun("linphonecsh", "generic", "answer");
                log.info("auto-answer: поднята трубка на входящий звонок");
            }
        }
    }

    private static List<IndexedDevice> parseIndexed(String raw) {
        List<IndexedDevice> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String line : raw.split("\\r?\\n")) {
            Matcher m = INDEXED_LINE.matcher(line.trim());
            if (!m.matches()) continue;
            int idx = Integer.parseInt(m.group(1));
            String name = m.group(2).trim();
            out.add(new IndexedDevice(idx, name));
        }
        out.sort(Comparator.comparingInt(IndexedDevice::getIndex));
        return out;
    }

    private static Integer findBestIndex(List<IndexedDevice> devices, String wanted) {
        if (devices == null || devices.isEmpty()) return null;
        if (wanted == null || wanted.trim().isEmpty()) return null;

        String w = wanted.trim().toLowerCase();

        // Some UIs store friendly ALSA labels like:
        // "USB Audio Device / USB Audio (hw:3,0)"
        // while linphonecsh returns e.g. "PulseAudio Unknown: USB Audio Device Analog Stereo".
        // Build a few simplified variants to match more reliably.
        List<String> wantedVariants = new ArrayList<>();
        wantedVariants.add(w);
        String noParens = w.replaceAll("\\s*\\([^)]*\\)\\s*", " ").replaceAll("\\s+", " ").trim();
        if (!noParens.isEmpty()) wantedVariants.add(noParens);
        // Take first segment before " / " (common in our LinuxDeviceScanner labels)
        String beforeSlash = noParens.split("\\s*/\\s*", 2)[0].trim();
        if (!beforeSlash.isEmpty() && !beforeSlash.equals(noParens)) wantedVariants.add(beforeSlash);
        // Remove trailing " (hw:X,Y)" leftovers and other suffixes after " (" if any
        int parIdx = noParens.indexOf(" (");
        if (parIdx > 0) {
            String head = noParens.substring(0, parIdx).trim();
            if (!head.isEmpty()) wantedVariants.add(head);
        }

        for (String vv : wantedVariants) {
            if (vv == null || vv.isBlank()) continue;

            // если строка содержит /dev/videoX — используем это как ключ
            Matcher mm = DEV_VIDEO.matcher(vv);
            if (mm.find()) {
                String dev = mm.group(1).toLowerCase();
                for (IndexedDevice d : devices) {
                    String n = (d.getName() == null ? "" : d.getName()).toLowerCase();
                    if (n.contains(dev) || n.contains(dev.replace("/dev/", ""))) return d.getIndex();
                }
            }

            String vNorm = vv.replaceAll("\\s*\\[unknown\\]\\s*", " ").trim();
            for (IndexedDevice d : devices) {
                String n = (d.getName() == null ? "" : d.getName()).toLowerCase();
                if (n.isEmpty()) continue;
                String nNorm = n.replaceAll("\\s*\\[unknown\\]\\s*", " ").trim();
                if (n.contains(vv) || vv.contains(n)) return d.getIndex();
                if (nNorm.contains(vNorm) || vNorm.contains(nNorm)) return d.getIndex();
            }
        }

        if (w.startsWith("/dev/video")) {
            String shortV = w.replace("/dev/", "");
            for (IndexedDevice d : devices) {
                String n = (d.getName() == null ? "" : d.getName()).toLowerCase();
                if (n.contains(shortV)) return d.getIndex();
            }
        }

        if ("default".equals(w)) {
            for (IndexedDevice d : devices) {
                String n = (d.getName() == null ? "" : d.getName()).toLowerCase();
                if (n.contains("default")) return d.getIndex();
            }
        }

        return null;
    }

    private static String trim(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static Optional<String> which(String exe) {
        CmdResult r = safeRunStatic("sh", "-lc", "command -v " + exe + " 2>/dev/null || true");
        String out = r.out == null ? "" : r.out.trim();
        if (!out.isEmpty()) return Optional.of(out);

        for (String path : new String[]{"/usr/bin/" + exe, "/usr/local/bin/" + exe}) {
            try {
                if (Files.isExecutable(Paths.get(path))) return Optional.of(path);
            } catch (Exception ignored) { }
        }

        CmdResult run = safeRunStatic(exe, "--version");
        String runOut = run.out == null ? "" : run.out.trim();
        if (!runOut.isEmpty() && !runOut.contains("No such file")) return Optional.of(exe);
        return Optional.empty();
    }

    private static final class CmdResult {
        final boolean ok;
        final String out;

        private CmdResult(boolean ok, String out) {
            this.ok = ok;
            this.out = out;
        }
    }

    private CmdResult safeRun(String... args) {
        return safeRunStatic(args);
    }

    private static CmdResult safeRunStatic(String... args) {
        List<String> cmd = new ArrayList<>();
        for (String a : args) cmd.add(a);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);

        if (args.length > 0 && ("linphonecsh".equals(args[0]) || "linphonec".equals(args[0]))) {
            pb.environment().remove("DISPLAY");
            pb.environment().remove("XAUTHORITY");
            pb.environment().remove("WAYLAND_DISPLAY");
        }

        try {
            Process p = pb.start();
            String out;
            try (InputStream is = p.getInputStream()) {
                out = readAll(is);
            }
            boolean finished = p.waitFor(20, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new CmdResult(false, "timeout");
            }
            int code = p.exitValue();
            if (code != 0) {
                log.debug("cmd failed ({}): {}", code, String.join(" ", cmd));
            }
            return new CmdResult(code == 0, out == null ? "" : out.trim());
        } catch (IOException e) {
            return new CmdResult(false, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CmdResult(false, "interrupted");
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
