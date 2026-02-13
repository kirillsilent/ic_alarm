package app.alarm.web;

import app.alarm.call.CallOutcome;
import app.alarm.call.VideoCallService;
import app.alarm.devices.DeviceOption;
import app.alarm.devices.DeviceScanResult;
import app.alarm.devices.DeviceScanner;
import app.alarm.linphone.IndexedDevice;
import app.alarm.linphone.LinphoneApplyResult;
import app.alarm.linphone.LinphoneDevices;
import app.alarm.linphone.LinphoneManager;
import app.alarm.linphone.LinphoneStatus;
import app.alarm.model.AppConfig;
import app.alarm.model.DeviceConfig;
import app.alarm.model.NetworkConfig;
import app.alarm.model.SipAccount;
import app.alarm.model.SipConfig;
import app.alarm.network.NetworkService;
import app.alarm.network.NetworkStatus;
import app.alarm.network.WifiNetwork;
import app.alarm.sip.SipProvisionResult;
import app.alarm.sip.SipProvisioner;
import app.alarm.sip.SipRegistrationService;
import app.alarm.sip.SipRegistrationStatus;
import app.alarm.store.ConfigStore;
import app.alarm.trigger.AlarmService;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.multipart.CompletedFileUpload;
import io.micronaut.http.annotation.Part;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Controller("/api/v2")
public class ApiV2Controller {
    private final ConfigStore store;
    private final String settingsPassword;
    private final Path planDir;
    private final SipProvisioner provisioner;
    private final SipRegistrationService sipReg;
    private final VideoCallService calls;
    private final AlarmService alarm;
    private final DeviceScanner deviceScanner;
    private final LinphoneManager linphone;
    private final NetworkService network;

    public ApiV2Controller(
            ConfigStore store,
            SipProvisioner provisioner,
            SipRegistrationService sipReg,
            VideoCallService calls,
            AlarmService alarm,
            DeviceScanner deviceScanner,
            LinphoneManager linphone,
            NetworkService network,
            @Value("${alarm.settings.password:}") String settingsPassword,
            @Value("${alarm.config.path:data/config.json}") String configPath
    ) {
        this.store = store;
        this.planDir = Path.of(configPath).getParent();
        this.provisioner = provisioner;
        this.sipReg = sipReg;
        this.calls = calls;
        this.alarm = alarm;
        this.deviceScanner = deviceScanner;
        this.linphone = linphone;
        this.network = network;
        this.settingsPassword = settingsPassword == null ? "" : settingsPassword;
    }

    @Post(uri = "/settings/check-password", consumes = MediaType.APPLICATION_JSON, produces = MediaType.APPLICATION_JSON)
    public Map<String, Boolean> checkSettingsPassword(@Body Map<String, String> body) {
        String pw = body != null ? body.get("password") : null;
        boolean ok = settingsPassword.equals(pw != null ? pw : "");
        return Map.of("ok", ok);
    }

    @Get(uri = "/config", produces = MediaType.APPLICATION_JSON)
    public AppConfig getConfig() {
        return store.load();
    }

    @Put(uri = "/config/sip", consumes = MediaType.APPLICATION_JSON, produces = MediaType.APPLICATION_JSON)
    public AppConfig setSip(@Body SipConfig sip) {
        AppConfig cfg = store.load();
        cfg.setSip(sip == null ? new SipConfig() : sip);
        AppConfig saved = store.save(cfg);
        sipReg.requestRefresh();
        return saved;
    }

    @Put(uri = "/config/devices", consumes = MediaType.APPLICATION_JSON, produces = MediaType.APPLICATION_JSON)
    public AppConfig setDevices(@Body DeviceConfig devices) {
        AppConfig cfg = store.load();
        cfg.setDevices(devices == null ? new DeviceConfig() : devices);
        return store.save(cfg);
    }

    @Put(uri = "/config/network", consumes = MediaType.APPLICATION_JSON, produces = MediaType.APPLICATION_JSON)
    public AppConfig setNetwork(@Body NetworkConfig networkCfg) {
        AppConfig cfg = store.load();
        cfg.setNetwork(networkCfg == null ? new NetworkConfig() : networkCfg);
        return store.save(cfg);
    }

    @Post(uri = "/sip/provision", produces = MediaType.APPLICATION_JSON)
    public HttpResponse<?> provisionSip() {
        AppConfig cfg = store.load();
        SipProvisionResult res = provisioner.provision(cfg.getSip());

        cfg.getSip().setUsername(res.getAccount());
        cfg.getSip().setPassword(res.getPassword());
        store.save(cfg);
        sipReg.requestRefresh();

        return HttpResponse.ok(res);
    }

    @Get(uri = "/sip/status", produces = MediaType.APPLICATION_JSON)
    public SipRegistrationStatus sipStatus() {
        return enrichSipStatus(sipReg.getStatus());
    }

    private SipRegistrationStatus enrichSipStatus(SipRegistrationStatus st) {
        SipConfig sip = store.load().getSip();
        boolean hasSip = sip != null
                && trim(sip.getServer()) != null
                && trim(sip.getUsername()) != null
                && trim(sip.getPassword()) != null;
        st.setConfigured(hasSip);
        st.setLinphoneInstalled(linphone.status().isInstalled());
        // When cached status has no registered value (e.g. after call), fetch live from daemon.
        if (st.getRegistered() == null && hasSip && linphone.status().isInstalled()) {
            Integer live = sipReg.fetchLiveRegistered();
            if (live != null) {
                st.setRegistered(live);
                st.setOk(live == 1);
                st.setMessage(live == 1 ? "registered" : "registered=" + live);
            }
        }
        return st;
    }

    private static String trim(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    @Post(uri = "/sip/register", produces = MediaType.APPLICATION_JSON)
    public SipRegistrationStatus sipRegisterNow() {
        sipReg.requestRefresh();
        return enrichSipStatus(sipReg.getStatus());
    }

    @Get(uri = "/network/status", produces = MediaType.APPLICATION_JSON)
    public NetworkStatus networkStatus(@QueryValue(value = "ifname", defaultValue = "") String ifname) {
        return network.status(ifname);
    }

    @Get(uri = "/network/wifi/scan", produces = MediaType.APPLICATION_JSON)
    public List<WifiNetwork> networkWifiScan(@QueryValue(value = "ifname", defaultValue = "") String ifname) {
        return network.scanWifi(ifname);
    }

    @Post(uri = "/network/apply", consumes = MediaType.APPLICATION_JSON, produces = MediaType.APPLICATION_JSON)
    public Map<String, Object> applyNetwork(@Body NetworkConfig networkCfg) {
        try {
            NetworkConfig cfg = networkCfg;
            if (cfg == null) {
                cfg = store.load().getNetwork();
            }
            String msg = network.apply(cfg);
            return Map.of("ok", true, "message", msg);
        } catch (Exception e) {
            return Map.of("ok", false, "message", e.getMessage());
        }
    }

    @Post(uri = "/call/start", produces = MediaType.APPLICATION_JSON)
    public CallOutcome startCall() {
        AppConfig cfg = store.load();
        return calls.start(cfg.getSip(), cfg.getDevices());
    }

    @Post(uri = "/call/stop", produces = MediaType.APPLICATION_JSON)
    public CallOutcome stopCall() {
        return calls.hangup();
    }

    @Post(uri = "/alarm/fire", produces = MediaType.APPLICATION_JSON)
    public CallOutcome fireAlarm() {
        return alarm.fire();
    }

    @Get(uri = "/devices/scan", produces = MediaType.APPLICATION_JSON)
    public DeviceScanResult scanDevices() {
        return deviceScanner.scan();
    }

    @Get(uri = "/linphone/status", produces = MediaType.APPLICATION_JSON)
    public LinphoneStatus linphoneStatus() {
        return linphone.status();
    }

    @Get(uri = "/linphone/devices", produces = MediaType.APPLICATION_JSON)
    public LinphoneDevices linphoneDevices() {
        LinphoneDevices ld = linphone.listDevices();
        DeviceScanResult os = deviceScanner.scan();
        DeviceConfig saved = store.load().getDevices();

        List<IndexedDevice> filteredSound = new ArrayList<>();
        for (IndexedDevice d : ld.getSoundcards()) {
            String n = d == null || d.getName() == null ? "" : d.getName().trim();
            if (n.isEmpty()) continue;
            String low = n.toLowerCase();
            if (low.contains("default")) continue; // hides virtual/default alias
            filteredSound.add(d);
        }
        if (!filteredSound.isEmpty()) {
            ld.setSoundcards(filteredSound);
        }

        List<IndexedDevice> filteredCams = new ArrayList<>();
        for (IndexedDevice d : ld.getWebcams()) {
            String n = d == null || d.getName() == null ? "" : d.getName().trim();
            if (n.isEmpty()) continue;
            String low = n.toLowerCase();
            // Keep only real V4L2 nodes, hide Linphone virtual camera sources.
            if (!low.contains("/dev/video")) continue;
            if (low.contains("staticimage")) continue;
            filteredCams.add(d);
        }
        if (!filteredCams.isEmpty()) {
            ld.setWebcams(filteredCams);
        }

        if (ld.getSoundcards().isEmpty() && (!os.getMicrophones().isEmpty() || !os.getSpeakers().isEmpty())) {
            List<IndexedDevice> merged = new ArrayList<>();
            int i = 0;
            for (DeviceOption o : os.getMicrophones()) {
                if (isVirtualAudioOption(o)) continue;
                merged.add(new IndexedDevice(i++, labelOrId(o)));
            }
            for (DeviceOption o : os.getSpeakers()) {
                if (isVirtualAudioOption(o)) continue;
                if (os.getMicrophones().stream().noneMatch(m -> labelOrId(m).equals(labelOrId(o)))) {
                    merged.add(new IndexedDevice(i++, labelOrId(o)));
                }
            }
            if (!merged.isEmpty()) ld.setSoundcards(merged);
        }

        if (!os.getCameras().isEmpty()) {
            List<IndexedDevice> cams = new ArrayList<>(ld.getWebcams());
            int idx = cams.size();
            for (DeviceOption o : os.getCameras()) {
                String label = labelOrId(o);
                if (!label.toLowerCase().contains("/dev/video")) continue;
                boolean exists = cams.stream().anyMatch(c -> label.equals(c.getName()));
                if (!exists) cams.add(new IndexedDevice(idx++, label));
            }
            ld.setWebcams(cams);
        }

        reduceToPrimaryCameras(ld, saved);

        // Keep currently saved selection visible to avoid "lost value" on UI refresh.
        if (saved != null) {
            ensurePresent(ld.getSoundcards(), trim(saved.getMicrophone()));
            ensurePresent(ld.getSoundcards(), trim(saved.getSpeaker()));
        }
        return ld;
    }

    private static String labelOrId(DeviceOption o) {
        if (o == null) return "";
        String l = o.getLabel();
        if (l != null && !l.isBlank()) return l.trim();
        String id = o.getId();
        return id != null ? id.trim() : "";
    }

    private static boolean isVirtualAudioOption(DeviceOption o) {
        String x = labelOrId(o).toLowerCase();
        return x.contains("default");
    }

    private static void ensurePresent(List<IndexedDevice> list, String value) {
        if (list == null || value == null || value.isBlank()) return;
        boolean exists = list.stream().anyMatch(d -> value.equals(d.getName()));
        if (!exists) {
            int idx = list.stream().mapToInt(IndexedDevice::getIndex).max().orElse(-1) + 1;
            list.add(new IndexedDevice(idx, value));
        }
    }

    private static void reduceToPrimaryCameras(LinphoneDevices ld, DeviceConfig saved) {
        List<IndexedDevice> cams = ld.getWebcams();
        if (cams == null || cams.isEmpty()) return;

        String savedCam = saved == null ? null : trim(saved.getCamera());
        List<IndexedDevice> out = new ArrayList<>();

        IndexedDevice keepSaved = null;
        if (savedCam != null) {
            keepSaved = cams.stream().filter(c -> savedCam.equals(c.getName())).findFirst().orElse(null);
        }

        IndexedDevice keepBuiltIn = cams.stream()
                .filter(c -> c.getName() != null && c.getName().toLowerCase().contains("/dev/video14"))
                .findFirst()
                .orElse(null);
        if (keepBuiltIn == null) {
            keepBuiltIn = cams.stream()
                    .filter(c -> c.getName() != null && (c.getName().toLowerCase().contains("capture") || c.getName().toLowerCase().contains("unicam")))
                    .findFirst()
                    .orElse(null);
        }

        IndexedDevice keepUsb = cams.stream()
                .filter(c -> c.getName() != null && (c.getName().toLowerCase().contains("usb") || c.getName().toLowerCase().contains("uvc")))
                .findFirst()
                .orElse(null);

        // Базово показываем одну выбранную/основную камеру.
        if (keepSaved != null) {
            out.add(keepSaved);
        } else if (keepBuiltIn != null) {
            out.add(keepBuiltIn);
        }
        // USB-камера добавляется как второй вариант только если реально есть.
        if (keepUsb != null && !containsCameraName(out, keepUsb.getName())) out.add(keepUsb);

        if (out.isEmpty()) out.add(cams.get(0));
        if (out.size() > 2) {
            out = new ArrayList<>(out.subList(0, 2));
        }

        List<IndexedDevice> reindexed = new ArrayList<>();
        for (int i = 0; i < out.size(); i++) {
            reindexed.add(new IndexedDevice(i, out.get(i).getName()));
        }
        ld.setWebcams(reindexed);
    }

    private static boolean containsCameraName(List<IndexedDevice> list, String name) {
        if (list == null || name == null) return false;
        for (IndexedDevice d : list) {
            if (d != null && name.equals(d.getName())) return true;
        }
        return false;
    }

    @Post(uri = "/linphone/apply", produces = MediaType.APPLICATION_JSON)
    public LinphoneApplyResult linphoneApply() {
        AppConfig cfg = store.load();
        return linphone.apply(cfg.getDevices());
    }

    @Post(uri = "/linphone/restart", produces = MediaType.APPLICATION_JSON)
    public LinphoneApplyResult linphoneRestart() {
        linphone.stopDaemon();
        linphone.ensureDaemon();
        return LinphoneApplyResult.ok("linphone daemon restarted");
    }

    @Post(uri = "/plan/upload", consumes = MediaType.MULTIPART_FORM_DATA, produces = MediaType.APPLICATION_JSON)
    public Map<String, Object> uploadPlan(@Part("file") CompletedFileUpload file) throws IOException {
        String fn = file.getFilename();
        if (fn == null || fn.isBlank()) {
            return Map.of("ok", false, "message", "Файл не выбран");
        }
        String ext = "";
        int dot = fn.lastIndexOf('.');
        if (dot > 0 && dot < fn.length() - 1) {
            ext = fn.substring(dot).toLowerCase();
            if (!ext.matches("\\.(png|jpg|jpeg|webp|gif|svg)")) ext = ".png";
        } else {
            ext = ".png";
        }
        Files.createDirectories(planDir);
        Path dest = planDir.resolve("plan" + ext);
        try (var in = file.getInputStream()) {
            Files.copy(in, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        for (String old : new String[]{"plan.png", "plan.jpg", "plan.jpeg", "plan.webp", "plan.gif", "plan.svg"}) {
            Path p = planDir.resolve(old);
            if (!p.equals(dest) && Files.exists(p)) Files.delete(p);
        }
        return Map.of("ok", true, "message", "План обновлён", "url", "/api/v2/plan?t=" + System.currentTimeMillis());
    }

    @Get(uri = "/plan")
    public HttpResponse<?> getPlan() throws IOException {
        for (String name : new String[]{"plan.png", "plan.jpg", "plan.jpeg", "plan.webp", "plan.gif", "plan.svg"}) {
            Path p = planDir.resolve(name);
            if (Files.exists(p)) {
                byte[] bytes = Files.readAllBytes(p);
                String ct = name.endsWith(".png") ? "image/png"
                        : name.endsWith(".jpg") || name.endsWith(".jpeg") ? "image/jpeg"
                        : name.endsWith(".webp") ? "image/webp"
                        : name.endsWith(".gif") ? "image/gif"
                        : "image/svg+xml";
                return HttpResponse.ok(bytes).contentType(ct).header("Cache-Control", "no-cache");
            }
        }
        return HttpResponse.notFound();
    }
}

