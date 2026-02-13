package app.alarm.network;

import app.alarm.model.NetworkConfig;
import io.micronaut.core.annotation.Introspected;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Singleton;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Singleton
public class NetworkService {
    private static final Logger log = LoggerFactory.getLogger(NetworkService.class);
    private static final String WIFI_PROFILE = "alarm-wifi";
    private static final String ETH_PROFILE = "alarm-eth0";

    public List<WifiNetwork> scanWifi(String ifname) {
        String iface = trimToNull(ifname);
        if (iface == null) iface = detectInterfaceByType("wifi").orElse("wlan0");
        if (!iface.startsWith("wlan")) return List.of();
        CmdResult r = nmcli("-f", "IN-USE,SSID,SIGNAL,SECURITY", "device", "wifi", "list", "ifname", iface, "--rescan", "yes");
        if (!r.ok) return List.of();

        List<WifiNetwork> out = new ArrayList<>();
        for (String line : safeLines(r.out)) {
            List<String> parts = splitByColon(line, 4);
            if (parts.size() < 4) continue;
            boolean active = "*".equals(parts.get(0).trim());
            String ssid = parts.get(1).trim();
            if (ssid.isEmpty() || "--".equals(ssid)) continue;
            int signal = parseInt(parts.get(2), 0);
            String security = parts.get(3).trim();
            out.add(new WifiNetwork(ssid, signal, security, active));
        }
        out.sort(Comparator.comparingInt(WifiNetwork::getSignal).reversed());
        return out;
    }

    public NetworkStatus status(String ifname) {
        NetworkStatus st = new NetworkStatus();
        st.setAvailable(which("nmcli").isPresent());
        if (!st.isAvailable()) {
            st.setMessage("nmcli не найден");
            return st;
        }

        String iface = trimToNull(ifname);
        if (iface == null) iface = detectPreferredInterface().orElse("wlan0");
        st.setInterfaceName(iface);

        CmdResult devShow = nmcli("-f", "GENERAL.CONNECTION,IP4.ADDRESS,IP4.GATEWAY,IP4.DNS", "device", "show", iface);
        if (!devShow.ok) {
            st.setMessage("Интерфейс не найден: " + iface);
            return st;
        }

        String activeConn = readKey(devShow.out, "GENERAL.CONNECTION");
        activeConn = blankToNull(activeConn);
        if ("--".equals(activeConn)) activeConn = null;
        st.setConnectionName(activeConn);

        if (activeConn != null) {
            CmdResult show = nmcli("connection", "show", activeConn);
            if (show.ok) {
                st.setConnectedSsid(readKey(show.out, "802-11-wireless.ssid"));
                String method = readKey(show.out, "ipv4.method");
                st.setDhcp(!"manual".equalsIgnoreCase(method));
                String confAddr = readKey(show.out, "ipv4.addresses");
                if (confAddr != null && confAddr.contains("/")) {
                    String[] p = confAddr.split("/", 2);
                    st.setPrefixLength(parseInt(p[1], 24));
                }
                List<String> confDns = parseDns(readKey(show.out, "ipv4.dns"));
                if (!confDns.isEmpty()) st.setDns1(confDns.get(0));
                if (confDns.size() > 1) st.setDns2(confDns.get(1));
            }
        } else {
            st.setDhcp(true);
        }

        String runtimeAddr = readKey(devShow.out, "IP4.ADDRESS[1]");
        if (runtimeAddr != null && runtimeAddr.contains("/")) {
            String[] p = runtimeAddr.split("/", 2);
            st.setIpAddress(p[0].trim());
            if (st.getPrefixLength() == null) st.setPrefixLength(parseInt(p[1], 24));
        } else {
            st.setIpAddress(blankToNull(runtimeAddr));
        }
        st.setGateway(blankToNull(readKey(devShow.out, "IP4.GATEWAY")));
        List<String> runtimeDns = parseDns(readKey(devShow.out, "IP4.DNS[1]"));
        if (st.getDns1() == null && !runtimeDns.isEmpty()) st.setDns1(runtimeDns.get(0));
        if (st.getDns2() == null && runtimeDns.size() > 1) st.setDns2(runtimeDns.get(1));
        st.setMessage(activeConn == null ? "Интерфейс не подключен" : "OK");
        return st;
    }

    public String apply(NetworkConfig cfg) {
        if (cfg == null) {
            throw new IllegalArgumentException("network config is empty");
        }
        String ifname = trimToNull(cfg.getInterfaceName());
        if (ifname == null) ifname = detectPreferredInterface().orElse("wlan0");

        String profile = ifname.startsWith("eth") ? ETH_PROFILE : WIFI_PROFILE;
        if (ifname.startsWith("wlan")) {
            String ssid = trimToNull(cfg.getSsid());
            if (ssid == null) {
                throw new IllegalArgumentException("SSID не указан");
            }
            String pass = trimToNull(cfg.getPassword());
            CmdResult connect = pass == null
                    ? nmcli("device", "wifi", "connect", ssid, "ifname", ifname, "name", profile)
                    : nmcli("device", "wifi", "connect", ssid, "password", pass, "ifname", ifname, "name", profile);
            if (!connect.ok) {
                CmdResult upExisting = nmcli("connection", "up", profile);
                if (!upExisting.ok) {
                    throw new IllegalStateException("Не удалось подключиться к Wi-Fi: " + oneLine(connect.out));
                }
            }
        } else if (ifname.startsWith("eth")) {
            ensureEthernetProfile(ifname, profile);
        } else {
            throw new IllegalArgumentException("Неподдерживаемый интерфейс: " + ifname);
        }

        if (cfg.isDhcp()) {
            CmdResult m = nmcli("connection", "modify", profile,
                    "ipv4.method", "auto",
                    "ipv4.addresses", "",
                    "ipv4.gateway", "",
                    "ipv4.dns", "",
                    "ipv4.ignore-auto-dns", "no");
            if (!m.ok) throw new IllegalStateException("Не удалось включить DHCP: " + oneLine(m.out));
        } else {
            String ip = trimToNull(cfg.getIpAddress());
            String gw = trimToNull(cfg.getGateway());
            Integer prefix = cfg.getPrefixLength();
            if (ip == null || gw == null || prefix == null) {
                throw new IllegalArgumentException("Для static нужны IP, mask/prefix и gateway");
            }
            if (prefix < 1 || prefix > 32) {
                throw new IllegalArgumentException("Prefix должен быть 1..32");
            }
            String dnsCsv = joinDns(trimToNull(cfg.getDns1()), trimToNull(cfg.getDns2()));
            CmdResult m = nmcli("connection", "modify", profile,
                    "ipv4.method", "manual",
                    "ipv4.addresses", ip + "/" + prefix,
                    "ipv4.gateway", gw,
                    "ipv4.dns", dnsCsv,
                    "ipv4.ignore-auto-dns", "yes");
            if (!m.ok) throw new IllegalStateException("Не удалось применить static: " + oneLine(m.out));
        }

        CmdResult up = nmcli("connection", "up", profile);
        if (!up.ok) {
            throw new IllegalStateException("Не удалось поднять подключение: " + oneLine(up.out));
        }
        String target = ifname.startsWith("wlan") ? trimToNull(cfg.getSsid()) : ifname;
        return "Сеть применена: " + target + " (" + ifname + ", " + (cfg.isDhcp() ? "DHCP" : "static") + ")";
    }

    private CmdResult nmcli(String... args) {
        List<String> cmd = new ArrayList<>();
        // service runs as pi, networking changes need root.
        cmd.add("sudo");
        cmd.add("-n");
        cmd.add("nmcli");
        cmd.add("-t");
        cmd.add("--escape");
        cmd.add("no");
        for (String a : args) cmd.add(a);
        return run(cmd);
    }

    private Optional<String> detectInterfaceByType(String type) {
        CmdResult r = nmcli("device", "status");
        if (!r.ok) return Optional.empty();
        for (String line : safeLines(r.out)) {
            List<String> p = splitByColon(line, 4);
            if (p.size() < 2) continue;
            if (type.equalsIgnoreCase(p.get(1).trim())) {
                String dev = p.get(0).trim();
                if (!dev.isBlank()) return Optional.of(dev);
            }
        }
        return Optional.empty();
    }

    private Optional<String> detectPreferredInterface() {
        CmdResult r = nmcli("device", "status");
        if (!r.ok) return Optional.empty();
        String firstWifi = null;
        String firstEth = null;
        for (String line : safeLines(r.out)) {
            List<String> p = splitByColon(line, 4);
            if (p.size() < 4) continue;
            String dev = p.get(0).trim();
            String type = p.get(1).trim();
            String state = p.get(2).trim();
            if (dev.isEmpty()) continue;
            if ("ethernet".equals(type)) {
                if (state.contains("connected")) return Optional.of(dev);
                if (firstEth == null) firstEth = dev;
            } else if ("wifi".equals(type) && !dev.startsWith("p2p-")) {
                if (state.contains("connected")) return Optional.of(dev);
                if (firstWifi == null) firstWifi = dev;
            }
        }
        if (firstEth != null) return Optional.of(firstEth);
        if (firstWifi != null) return Optional.of(firstWifi);
        return Optional.empty();
    }

    private void ensureEthernetProfile(String ifname, String profile) {
        CmdResult list = nmcli("connection", "show");
        if (list.ok && list.out != null && list.out.contains(profile + ":")) return;
        CmdResult add = nmcli("connection", "add", "type", "ethernet", "ifname", ifname, "con-name", profile, "autoconnect", "yes");
        if (!add.ok) {
            throw new IllegalStateException("Не удалось создать профиль ethernet: " + oneLine(add.out));
        }
    }

    private static String joinDns(String dns1, String dns2) {
        if (dns1 == null && dns2 == null) return "";
        if (dns1 != null && dns2 != null) return dns1 + "," + dns2;
        return dns1 != null ? dns1 : dns2;
    }

    private static List<String> parseDns(String dnsRaw) {
        String v = blankToNull(dnsRaw);
        if (v == null) return List.of();
        String[] parts = v.replace(";", ",").split(",");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static String readKey(String text, String key) {
        if (text == null) return null;
        String prefix = key + ":";
        for (String line : text.split("\\r?\\n")) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    private static List<String> splitByColon(String line, int maxParts) {
        List<String> out = new ArrayList<>();
        if (line == null) return out;
        int start = 0;
        for (int i = 1; i < maxParts; i++) {
            int idx = line.indexOf(':', start);
            if (idx < 0) break;
            out.add(line.substring(start, idx));
            start = idx + 1;
        }
        out.add(start <= line.length() ? line.substring(start) : "");
        return out;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s == null ? "" : s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static String blankToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static List<String> safeLines(String s) {
        if (s == null || s.isBlank()) return List.of();
        List<String> lines = new ArrayList<>();
        for (String line : s.split("\\r?\\n")) {
            if (!line.isBlank()) lines.add(line);
        }
        return lines;
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+", " ").trim();
    }

    private static Optional<String> which(String exe) {
        CmdResult r = run(List.of("sh", "-lc", "command -v " + exe + " 2>/dev/null || true"));
        String out = r.out == null ? "" : r.out.trim();
        return out.isEmpty() ? Optional.empty() : Optional.of(out);
    }

    private static CmdResult run(List<String> cmd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        try {
            Process p = pb.start();
            String out;
            try (InputStream is = p.getInputStream()) {
                out = readAll(is);
            }
            boolean finished = p.waitFor(35, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new CmdResult(false, "timeout");
            }
            return new CmdResult(p.exitValue() == 0, out == null ? "" : out.trim());
        } catch (Exception e) {
            log.debug("network command failed: {}", cmd, e);
            return new CmdResult(false, e.getMessage());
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

    @Introspected
    private static final class CmdResult {
        final boolean ok;
        final String out;

        private CmdResult(boolean ok, String out) {
            this.ok = ok;
            this.out = out;
        }
    }
}
