package app.alarm.trigger;

import io.micronaut.context.annotation.Value;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.runtime.server.event.ServerStartupEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.PreDestroy;
import javax.inject.Singleton;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * GPIO: сначала пробуем sysfs (/sys/class/gpio), при "Invalid argument" — gpiomon (gpiod).
 * Нужен пользователь в группе gpio. Для gpiomon: apt install gpiod.
 */
@Singleton
public class GpioAlarmTrigger implements ApplicationEventListener<ServerStartupEvent> {

    @Override
    public void onApplicationEvent(ServerStartupEvent event) {}

    private static final Logger log = LoggerFactory.getLogger(GpioAlarmTrigger.class);

    private final AlarmService alarm;
    private final int bcmPin;
    private final boolean triggerOnHigh;
    private final boolean enabled;
    private final String gpioChip;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gpio-alarm-trigger");
        t.setDaemon(true);
        return t;
    });

    private Thread pollThread;
    private Process gpiomonProcess;
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** После срабатывания не звонить снова до истечения cooldown (защита от цикла). */
    private final AtomicLong lastFireTimeMs = new AtomicLong(0);
    private final long cooldownMs;
    /** Путь к WAV-файлу гудка при нажатии (пусто = не воспроизводить). */
    private final String beepWavPath;
    /** ALSA-устройство для гудка (например plughw:1,0). Пусто = default. */
    private final String beepAlsaDevice;

    public GpioAlarmTrigger(
            AlarmService alarm,
            @Value("${gpio.enabled:false}") boolean enabled,
            @Value("${gpio.bcm-pin:4}") int bcmPin,
            @Value("${gpio.gpiochip:gpiochip0}") String gpioChip,
            @Value("${gpio.trigger-on-high:true}") boolean triggerOnHigh,
            @Value("${gpio.cooldown-seconds:15}") int cooldownSeconds,
            @Value("${gpio.beep-wav-path:}") String beepWavPath,
            @Value("${gpio.beep-alsa-device:}") String beepAlsaDevice
    ) {
        this.alarm = alarm;
        this.enabled = enabled;
        this.bcmPin = bcmPin;
        this.gpioChip = gpioChip != null ? gpioChip : "gpiochip0";
        this.triggerOnHigh = triggerOnHigh;
        this.cooldownMs = Math.max(0, cooldownSeconds) * 1000L;
        this.beepWavPath = beepWavPath != null ? beepWavPath.trim() : "";
        this.beepAlsaDevice = beepAlsaDevice != null ? beepAlsaDevice.trim() : "";
        log.info("GpioAlarmTrigger created, enabled={}, bcmPin={}, gpiochip={}, triggerOnHigh={}, cooldown={}s, beepWavPath={}, beepAlsaDevice={}", enabled, bcmPin, this.gpioChip, triggerOnHigh, cooldownSeconds, this.beepWavPath.isEmpty() ? "(off)" : this.beepWavPath, this.beepAlsaDevice.isEmpty() ? "default" : this.beepAlsaDevice);
        if (enabled) {
            initGpio();
        } else {
            log.info("GPIO alarm trigger disabled (gpio.enabled=false)");
        }
    }

    private void initGpio() {
        if (trySysfs()) return;
        tryGpiomon();
    }

    /** Старый sysfs — на Bookworm/Pi5 часто даёт Invalid argument. */
    private boolean trySysfs() {
        Path export = Path.of("/sys/class/gpio/export");
        Path gpioDir = Path.of("/sys/class/gpio/gpio" + bcmPin);
        Path direction = gpioDir.resolve("direction");
        Path valuePath = gpioDir.resolve("value");
        try {
            if (!Files.exists(gpioDir)) {
                Files.writeString(export, String.valueOf(bcmPin));
                Thread.sleep(150);
            }
            if (!Files.exists(gpioDir)) return false;
            Files.writeString(direction, "in");
            running.set(true);
            pollThread = new Thread(() -> {
                boolean lastHigh = readValue(valuePath);
                while (running.get()) {
                    try {
                        Thread.sleep(30);
                        boolean high = readValue(valuePath);
                        if (high == triggerOnHigh && high != lastHigh) {
                            tryFireAlarm();
                        }
                        lastHigh = high;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Exception e) {
                        log.trace("GPIO poll: {}", e.getMessage());
                    }
                }
            }, "gpio-sysfs-poll");
            pollThread.setDaemon(true);
            pollThread.start();
            log.info("GPIO alarm trigger enabled on BCM {} (sysfs, trigger on {})", bcmPin, triggerOnHigh ? "HIGH" : "LOW");
            return true;
        } catch (Exception e) {
            log.debug("sysfs GPIO failed for BCM {}: {}", bcmPin, e.getMessage());
            return false;
        }
    }

    /** gpiomon (gpiod) — работает на Bookworm/Pi5 без демона. Требует: apt install gpiod. */
    private void tryGpiomon() {
        String edge = triggerOnHigh ? "rising" : "falling";
        String bias = triggerOnHigh ? "pull-down" : "pull-up";
        List<String> cliV2 = List.of(
                "gpiomon", "--chip", gpioChip, "--edges", edge, "--bias", bias, String.valueOf(bcmPin)
        );
        List<String> cliV1 = new ArrayList<>();
        cliV1.add("gpiomon");
        cliV1.add("-B");
        cliV1.add(bias);
        cliV1.add(triggerOnHigh ? "-r" : "-f");
        cliV1.add(gpioChip);
        cliV1.add(String.valueOf(bcmPin));

        Exception firstAttemptError = null;
        try {
            gpiomonProcess = startGpiomonProcess(cliV2);
        } catch (Exception e) {
            firstAttemptError = e;
            try {
                gpiomonProcess = startGpiomonProcess(cliV1);
            } catch (Exception e2) {
                log.warn("GPIO init failed (sysfs и gpiomon): first try '{}', fallback '{}'. Установите gpiod: sudo apt install gpiod",
                        firstAttemptError.getMessage(), e2.getMessage());
                return;
            }
        }

        try {
            running.set(true);
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(gpiomonProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    while (running.get() && gpiomonProcess.isAlive()) {
                        String line = r.readLine();
                        if (line == null) break;
                        log.info("GPIO BCM {} -> firing alarm (SIP call)", bcmPin);
                        tryFireAlarm();
                    }
                } catch (Exception e) {
                    if (running.get()) log.debug("gpiomon reader: {}", e.getMessage());
                }
            }, "gpio-gpiomon-reader");
            reader.setDaemon(true);
            reader.start();
            log.info("GPIO alarm trigger enabled on BCM {} (gpiomon {}, trigger on {})", bcmPin, gpioChip, triggerOnHigh ? "HIGH" : "LOW");
        } catch (Exception e) {
            log.warn("GPIO init failed (sysfs и gpiomon): {}. Установите gpiod: sudo apt install gpiod", e.getMessage());
        }
    }

    /**
     * gpiomon v1/v2 имеют несовместимые CLI-ключи.
     * Если процесс завершился сразу, считаем запуск неуспешным и пробуем альтернативный формат.
     */
    private Process startGpiomonProcess(List<String> command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        if (process.waitFor(300, TimeUnit.MILLISECONDS)) {
            String reason;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line = r.readLine();
                reason = (line == null || line.isBlank()) ? "(no output)" : line;
            }
            throw new IOException("gpiomon command failed: " + String.join(" ", command) + " -> " + reason);
        }
        return process;
    }

    /** Срабатывание только если прошёл cooldown после предыдущего звонка (защита от цикла). */
    private void tryFireAlarm() {
        long now = System.currentTimeMillis();
        long last = lastFireTimeMs.get();
        if (now - last < cooldownMs) {
            log.debug("GPIO BCM {} игнор: cooldown (осталось {} мс)", bcmPin, cooldownMs - (now - last));
            return;
        }
        lastFireTimeMs.set(now);
        executor.execute(() -> {
            try {
                if (!beepWavPath.isEmpty()) {
                    playBeepWav();
                }
                var outcome = alarm.fire();
                log.info("GPIO-triggered alarm result: {}", outcome.getMessage());
            } catch (Exception e) {
                log.error("GPIO-triggered alarm failed", e);
            }
        });
    }

    /** Воспроизведение WAV-гудка до начала вызова. Если beepAlsaDevice не задан — пробуем default и plughw:0,0..4,0 (без aplay -l, чтобы не зависать). */
    private void playBeepWav() {
        try {
            Path path = Paths.get(beepWavPath).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path)) {
                log.warn("beep WAV not found: {} (положите файл в data/beep.wav)", path);
                return;
            }
            String pathStr = path.toString();
            if (!beepAlsaDevice.isEmpty()) {
                if (playOneDevice(pathStr, beepAlsaDevice)) {
                    log.info("GPIO: гудок на {}", beepAlsaDevice);
                }
                return;
            }
            List<String> devices = List.of("default", "plughw:0,0", "plughw:1,0", "plughw:2,0", "plughw:3,0", "plughw:4,0");
            for (String dev : devices) {
                if (playOneDevice(pathStr, dev)) {
                    log.info("GPIO: гудок воспроизведён на {}", dev);
                    return;
                }
            }
            log.debug("GPIO: гудок не воспроизведён ни на одном устройстве");
        } catch (Exception e) {
            log.warn("beep on press failed: {}", e.getMessage());
        }
    }

    /** Возвращает true, если воспроизведение прошло успешно (макс 2 с). */
    private boolean playOneDevice(String wavPath, String alsaDevice) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("aplay");
            cmd.add("-q");
            if (!"default".equals(alsaDevice)) {
                cmd.add("-D");
                cmd.add(alsaDevice);
            }
            cmd.add(wavPath);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            boolean finished = p.waitFor(2, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean readValue(Path valuePath) {
        try {
            return "1".equals(Files.readString(valuePath).trim());
        } catch (Exception e) {
            return false;
        }
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        if (gpiomonProcess != null && gpiomonProcess.isAlive()) {
            gpiomonProcess.destroyForcibly();
        }
        if (pollThread != null) {
            pollThread.interrupt();
        }
        executor.shutdown();
        try {
            Path unexport = Path.of("/sys/class/gpio/unexport");
            if (Files.exists(unexport)) {
                Files.writeString(unexport, String.valueOf(bcmPin));
            }
        } catch (Exception e) {
            log.debug("GPIO unexport: {}", e.getMessage());
        }
    }
}
