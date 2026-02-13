package app.alarm.call;

import app.alarm.linphone.LinphoneApplyResult;
import app.alarm.linphone.LinphoneLock;
import app.alarm.linphone.LinphoneManager;
import app.alarm.model.DeviceConfig;
import app.alarm.model.SipConfig;
import io.micronaut.context.annotation.Value;
import javax.annotation.PreDestroy;
import javax.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Singleton
public class LinphoneCshVideoCallService implements VideoCallService {
    private static final Logger log = LoggerFactory.getLogger(LinphoneCshVideoCallService.class);

    private final boolean dryRun;
    private final LinphoneManager linphone;
    private boolean initialized = false;
    private String lastRegKey = null;

    public LinphoneCshVideoCallService(
            @Value("${linphone.dry-run:false}") boolean dryRun,
            LinphoneManager linphone
    ) {
        this.dryRun = dryRun;
        this.linphone = linphone;
    }

    @Override
    public synchronized CallOutcome start(SipConfig sip, DeviceConfig devices) {
        if (sip == null) return CallOutcome.fail("SIP settings are missing");

        String server = trimToNull(sip.getServer());
        String user = trimToNull(sip.getUsername());
        String pass = trimToNull(sip.getPassword());
        String operator = trimToNull(sip.getOperator());

        if (server == null) return CallOutcome.fail("SIP server is empty");
        if (user == null) return CallOutcome.fail("SIP username is empty");
        if (pass == null) return CallOutcome.fail("SIP password is empty");
        if (operator == null) return CallOutcome.fail("Operator is empty");
        if (!linphone.status().isInstalled()) return CallOutcome.fail("linphonecsh not installed");

        HostPort hp = HostPort.parse(server);
        String target = buildSipTarget(operator, hp);
        if (dryRun) {
            return CallOutcome.ok("[dry-run] would call " + target);
        }

        try {
            synchronized (LinphoneLock.LOCK) {
            // Не убиваем демон — фоновая регистрация (SipRegistrationService) уже держит сессию.
            // Используем уже зарегистрированный демон, иначе звонок идёт "без регистрации" и сбрасывается.
            linphone.ensureDaemon();
            initialized = true;
            LinphoneApplyResult applied = linphone.apply(devices);
            if (!applied.isOk()) {
                log.warn("linphone apply devices: {}", applied.getMessage());
            }
            String proxy = (hp.port == null) ? hp.host : (hp.host + ":" + hp.port);
            String regKey = user + "@" + proxy;
            // Смена аккаунта — только сброс кэша. Демон не трогаем: после provision
            // SipRegistrationService уже перезапустил и зарегистрировал новый аккаунт.
            if (lastRegKey != null && !lastRegKey.equals(regKey)) {
                lastRegKey = null;
            }

            String regStatus = safe("linphonecsh", "status", "register");
            boolean alreadyRegistered = isRegisteredFor(regStatus, user, hp.host);

            if (!alreadyRegistered) {
                safe("linphonecsh", "unregister");
                String registerCmd = "register sip:" + user + "@" + hp.host + " " + hp.host + " " + pass;
                CmdResult reg = run("linphonecsh", "generic", registerCmd);
                if (!reg.ok) {
                    if (reg.out != null && reg.out.contains("Failed to connect pipe")) {
                        log.info("linphone daemon not ready, restarting and retrying once");
                        linphone.stopDaemon();
                        linphone.ensureDaemon();
                        sleep(2000);
                        reg = run("linphonecsh", "generic", registerCmd);
                    }
                    if (!reg.ok) return CallOutcome.fail("linphone register failed: " + reg.out);
                }
                lastRegKey = regKey;
                if (!waitRegistered()) {
                    String status = safe("linphonecsh", "status", "register");
                    String calls = safe("linphonecsh", "generic", "calls");
                    return CallOutcome.fail("sip not registered (" + status + "). " + calls);
                }
            } else {
                lastRegKey = regKey;
                log.debug("using existing SIP registration for {}", regKey);
            }

            CmdResult dial = run("linphonecsh", "dial", target);
            if (!dial.ok) return CallOutcome.fail("linphone dial failed: " + dial.out);

            String calls = safe("linphonecsh", "generic", "calls");
            return CallOutcome.ok("dialed " + target + ". " + calls);
            }
        } catch (Exception e) {
            log.error("call start error", e);
            return CallOutcome.fail("call start error: " + e.getMessage());
        }
    }

    @Override
    public synchronized CallOutcome hangup() {
        if (dryRun) return CallOutcome.ok("[dry-run] would hang up");
        if (!initialized) return CallOutcome.ok("not running");
        try {
            synchronized (LinphoneLock.LOCK) {
                CmdResult r = run("linphonecsh", "generic", "terminate");
                if (!r.ok) {
                    // Not fatal: depending on state there might be no call.
                    return CallOutcome.fail("hangup failed: " + r.out);
                }
                return CallOutcome.ok("hangup requested");
            }
        } catch (Exception e) {
            return CallOutcome.fail("hangup error: " + e.getMessage());
        }
    }

    @Override
    public synchronized CallOutcome shutdown() {
        if (dryRun) return CallOutcome.ok("[dry-run] would shutdown linphone");
        if (!initialized) return CallOutcome.ok("not running");
        try {
            synchronized (LinphoneLock.LOCK) {
                linphone.stopDaemon();
                initialized = false;
                return CallOutcome.ok("linphone stopped");
            }
        } catch (Exception e) {
            initialized = false;
            return CallOutcome.fail("shutdown error: " + e.getMessage());
        }
    }

    @PreDestroy
    void onStop() {
        try {
            shutdown();
        } catch (Exception ignored) {
        }
    }

    private static String buildSipTarget(String operator, String server) {
        String op = operator.trim();
        if (op.startsWith("sip:") || op.contains("@")) {
            return op.startsWith("sip:") ? op : "sip:" + op;
        }
        return "sip:" + op + "@" + server.trim();
    }

    private static String buildSipTarget(String operator, HostPort server) {
        String op = operator.trim();
        if (op.startsWith("sip:") || op.contains("@")) {
            return op.startsWith("sip:") ? op : "sip:" + op;
        }
        if (server.port != null) {
            return "sip:" + op + "@" + server.host + ":" + server.port;
        }
        return "sip:" + op + "@" + server.host;
    }

    /** Проверяет, что в status register уже зарегистрирован наш user@host. */
    private boolean isRegisteredFor(String regStatus, String user, String host) {
        if (regStatus == null || user == null || host == null) return false;
        if (!regStatus.contains("registered=1") && !(regStatus.contains("registered,") && regStatus.contains("identity=")))
            return false;
        String needle = user.trim() + "@" + host.trim();
        return regStatus.contains(needle) || regStatus.contains("sip:" + needle);
    }

    private boolean waitRegistered() {
        // linphonecsh register is async; poll status for a short time.
        // Important: do NOT treat a transient registered=-1 as a hard failure:
        // some linphone versions report -1 briefly before reaching 1.
        boolean sawNegative = false;
        for (int i = 0; i < 20; i++) { // ~10s
            String s = safe("linphonecsh", "status", "register");
            if (s != null) {
                if (s.contains("registered=1") || (s.contains("registered,") && s.contains("identity="))) {
                    return true;
                }
                if (s.contains("registered=-1")) {
                    sawNegative = true;
                }
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        // If we never observed registered=1 within timeout, consider it failed.
        // Whether we saw -1 or not is only for logging/UI (handled by caller).
        return false;
    }

    private String safe(String... cmd) {
        try {
            // "safe" calls are used for polling/status reads; avoid spamming INFO logs.
            CmdResult r = run(false, false, cmd);
            return (r.out == null ? "" : r.out.trim());
        } catch (Exception e) {
            return "";
        }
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

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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

    private CmdResult run(String... args) throws IOException, InterruptedException {
        return run(true, true, args);
    }

    private CmdResult run(boolean logOk, boolean logFail, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        for (String a : args) cmd.add(a);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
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
            if (logFail) {
                log.warn("command failed ({}): {}", code, cmdForLog);
            } else {
                log.debug("command failed ({}): {}", code, cmdForLog);
            }
        } else {
            if (logOk) {
                log.info("command ok: {}", cmdForLog);
            } else {
                log.debug("command ok: {}", cmdForLog);
            }
        }
        return new CmdResult(code == 0, out == null ? "" : out.trim());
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

