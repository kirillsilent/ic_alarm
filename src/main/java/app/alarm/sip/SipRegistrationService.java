package app.alarm.sip;

import app.alarm.linphone.LinphoneLock;
import app.alarm.linphone.LinphoneManager;
import app.alarm.model.SipConfig;
import app.alarm.store.ConfigStore;
import io.micronaut.context.annotation.Context;
import javax.annotation.PreDestroy;
import javax.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps SIP registration warm in background.
 *
 * Goals:
 * - registration happens BEFORE user presses "Test call"
 * - UI can show current status at all times
 * - avoid stale proxy/auth state by using a clean daemon (exit -> init)
 */
@Singleton
@Context
public class SipRegistrationService {
    private static final Logger log = LoggerFactory.getLogger(SipRegistrationService.class);
    private static final Pattern REGISTERED_RE = Pattern.compile("\\bregistered=([-\\d]+)\\b");
    private static final Pattern REGISTERED_IDENTITY = Pattern.compile("\\bregistered,\\s+identity=");
    private static final long OK_REFRESH_EVERY_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long FIRST_TICK_DELAY_SEC = 5;

    private final ConfigStore store;
    private final LinphoneManager linphone;

    private final ScheduledExecutorService exec;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicBoolean refreshRequested = new AtomicBoolean(false);
    private final AtomicBoolean inTick = new AtomicBoolean(false);
    private final AtomicReference<SipRegistrationStatus> status = new AtomicReference<>(new SipRegistrationStatus());

    private volatile Integer lastLoggedRegistered = null;

    public SipRegistrationService(ConfigStore store, LinphoneManager linphone) {
        this.store = store;
        this.linphone = linphone;
        this.exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sip-registration");
            t.setDaemon(true);
            return t;
        });

        // Periodic refresh: keep registration alive and recover after network issues.
        // First tick delayed to let network/linphone stabilize; avoids early failure.
        this.exec.scheduleWithFixedDelay(this::tickSafe, FIRST_TICK_DELAY_SEC, 15, TimeUnit.SECONDS);
    }

    public SipRegistrationStatus getStatus() {
        return status.get();
    }

    /** Fetch live registration status from daemon (e.g. after call, when cached is stale). */
    public Integer fetchLiveRegistered() {
        String raw = safe("linphonecsh", "status", "register");
        return parseRegistered(raw);
    }

    /** Ask service to re-register ASAP (after SIP config changes). */
    public void requestRefresh() {
        refreshRequested.set(true);
        exec.execute(this::tickSafe);
    }

    private void tickSafe() {
        if (!running.get()) return;
        if (!inTick.compareAndSet(false, true)) return;
        try {
            tick();
        } catch (Exception e) {
            // Never kill the scheduler; keep an error status for UI.
            SipRegistrationStatus st = new SipRegistrationStatus();
            st.setConfigured(false);
            st.setLinphoneInstalled(false);
            st.setOk(false);
            st.setMessage("registration tick error: " + e.getMessage());
            st.setLastAttemptAtMs(System.currentTimeMillis());
            status.set(st);
            log.debug("sip registration tick failed", e);
        } finally {
            inTick.set(false);
        }
    }

    private void tick() {
        // Only do heavy work if requested, or if we are not registered.
        SipRegistrationStatus prev = status.get();
        boolean doWork = refreshRequested.getAndSet(false);
        Integer prevReg = prev == null ? null : prev.getRegistered();
        long now = System.currentTimeMillis();
        if (!doWork && prevReg != null && prevReg == 1) {
            long lastOk = prev.getLastSuccessAtMs();
            if (lastOk > 0 && (now - lastOk) < OK_REFRESH_EVERY_MS) {
            // already registered and no explicit refresh
            return;
            }
        }

        SipConfig sip = store.load().getSip();
        SipRegistrationStatus next = new SipRegistrationStatus();
        next.setLastAttemptAtMs(now);
        next.setLastSuccessAtMs(prev == null ? 0L : prev.getLastSuccessAtMs());

        String server = trimToNull(sip == null ? null : sip.getServer());
        String user = trimToNull(sip == null ? null : sip.getUsername());
        String pass = trimToNull(sip == null ? null : sip.getPassword());

        boolean configured = server != null && user != null && pass != null;
        next.setConfigured(configured);

        if (!configured) {
            next.setLinphoneInstalled(linphone.status().isInstalled());
            next.setOk(false);
            next.setRegistered(null);
            next.setMessage("SIP not configured");
            status.set(next);
            return;
        }

        boolean installed = linphone.status().isInstalled();
        next.setLinphoneInstalled(installed);
        if (!installed) {
            next.setOk(false);
            next.setRegistered(null);
            next.setMessage("linphonecsh not installed");
            status.set(next);
            return;
        }

        // Host may include port.
        HostPort hp = HostPort.parse(server);
        String proxy = (hp.port == null) ? hp.host : (hp.host + ":" + hp.port);

        // Hard reset daemon to avoid stale proxy/auth/identity.
        // IMPORTANT: do NOT hold LinphoneLock while waiting/sleeping/polling —
        // otherwise UI endpoints like /api/v2/linphone/devices will hang.
        linphone.stopDaemon();
        linphone.ensureDaemon();
        sleep(1000); // Daemon needs a moment after init (Habr).

        synchronized (LinphoneLock.LOCK) {
            safe("linphonecsh", "unregister");
        }

        // Use generic "register sip:user@host host pass" — Habr/linphonec interactive format;
        // linphonecsh register --host/--username/--password often fails.
        String registerCmd = "register sip:" + user + "@" + hp.host + " " + hp.host + " " + pass;
        CmdResult registerRes;
        synchronized (LinphoneLock.LOCK) {
            registerRes = run(false, true, "linphonecsh", "generic", registerCmd);
        }
        if (!registerRes.ok && registerRes.out != null && registerRes.out.contains("Failed to connect pipe")) {
            // На холодном старте daemon иногда ещё не готов к register — даём один controlled retry.
            linphone.stopDaemon();
            linphone.ensureDaemon();
            sleep(1500);
            synchronized (LinphoneLock.LOCK) {
                safe("linphonecsh", "unregister");
                registerRes = run(false, true, "linphonecsh", "generic", registerCmd);
            }
        }

        // Daemon needs ~1s to process and reach SIP server before status is valid.
        sleep(1000);

        // Poll status for a short time; prefer a positive registration and
        // do not fail immediately on transient registered=-1 (it often appears
        // briefly even when final state is OK).
        String raw = "";
        Integer reg = null;
        for (int i = 0; i < 30; i++) { // ~15s
            synchronized (LinphoneLock.LOCK) {
                raw = safe("linphonecsh", "status", "register");
            }
            reg = parseRegistered(raw);
            if (reg != null && reg == 1) break;
            sleep(500);
        }

        next.setRawStatus(raw);
        next.setRegistered(reg);
        synchronized (LinphoneLock.LOCK) {
            next.setProxyList(safe("linphonecsh", "generic", "proxy list"));
            next.setProxyShowDefault(safe("linphonecsh", "generic", "proxy show default"));
            next.setStatesProxies(safe("linphonecsh", "generic", "states proxies"));
        }

        boolean ok = Objects.equals(next.getRegistered(), 1);
        next.setOk(ok);
        if (ok) {
            next.setLastSuccessAtMs(next.getLastAttemptAtMs());
            next.setMessage("registered");
        } else {
            String r = next.getRegistered() == null ? "?" : String.valueOf(next.getRegistered());
            String registerErr = registerRes.ok ? "" : "; registerCmd=" + safeOneLine(registerRes.out);
            next.setMessage("not registered (registered=" + r + registerErr + ")");
        }

        status.set(next);
        maybeLogChange(next);
    }

    private void maybeLogChange(SipRegistrationStatus st) {
        Integer r = st.getRegistered();
        boolean changed = !Objects.equals(lastLoggedRegistered, r);
        if (!changed && r != null && r == 1) return;

        lastLoggedRegistered = r;
        String when = Instant.ofEpochMilli(st.getLastAttemptAtMs()).toString();
        if (r != null && r == 1) {
            log.info("SIP registration OK at {}", when);
        } else {
            // keep at WARN but without secrets
            String msg = st.getMessage();
            String raw = safeOneLine(st.getRawStatus());
            log.warn("SIP registration FAILED at {}: {}. status={}", when, msg, raw);
        }
    }

    @PreDestroy
    void stop() {
        running.set(false);
        exec.shutdownNow();
    }

    private static Integer parseRegistered(String raw) {
        if (raw == null) return null;
        // "registered, identity=sip:..." — success (generic register format).
        if (REGISTERED_IDENTITY.matcher(raw).find()) return 1;
        Matcher m = REGISTERED_RE.matcher(raw);
        if (!m.find()) return null;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static String safeOneLine(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+", " ").trim();
    }

    private static final class HostPort {
        final String host;
        final Integer port;

        private HostPort(String host, Integer port) {
            this.host = host;
            this.port = port;
        }

        static HostPort parse(String server) {
            String s = server.trim();
            int idx = s.lastIndexOf(':');
            if (idx > 0 && idx < s.length() - 1) {
                String maybePort = s.substring(idx + 1);
                if (maybePort.matches("\\d{2,5}")) {
                    try {
                        return new HostPort(s.substring(0, idx), Integer.parseInt(maybePort));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            return new HostPort(s, null);
        }
    }

    private static final class CmdResult {
        final boolean ok;
        final String out;

        private CmdResult(boolean ok, String out) {
            this.ok = ok;
            this.out = out;
        }
    }

    private static CmdResult run(boolean logOk, boolean logFail, String... args) {
        List<String> cmd = new ArrayList<>();
        for (String a : args) cmd.add(a);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        try {
            Process p = pb.start();
            String out;
            try (InputStream is = p.getInputStream()) {
                out = readAll(is);
            }
            boolean finished = p.waitFor(25, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new CmdResult(false, "timeout running: " + formatCmdForLog(cmd));
            }
            int code = p.exitValue();
            String cmdForLog = formatCmdForLog(cmd);
            if (code != 0) {
                if (logFail) log.debug("linphone cmd failed ({}): {}", code, cmdForLog);
            } else {
                if (logOk) log.debug("linphone cmd ok: {}", cmdForLog);
            }
            return new CmdResult(code == 0, out == null ? "" : out.trim());
        } catch (Exception e) {
            return new CmdResult(false, e.getMessage());
        }
    }

    private static String safe(String... cmd) {
        CmdResult r = run(false, false, cmd);
        return r.out == null ? "" : r.out.trim();
    }

    private static String formatCmdForLog(List<String> cmd) {
        if (cmd == null || cmd.isEmpty()) return "";
        List<String> sanitized = new ArrayList<>(cmd);
        for (int i = 0; i < sanitized.size() - 1; i++) {
            String a = sanitized.get(i);
            if ("--password".equals(a) || "--passwd".equals(a)) {
                sanitized.set(i + 1, "***");
            }
        }
        return String.join(" ", sanitized);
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

