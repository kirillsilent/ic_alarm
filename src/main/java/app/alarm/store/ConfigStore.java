package app.alarm.store;

import app.alarm.model.AppConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micronaut.context.annotation.Value;
import javax.inject.Singleton;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@Singleton
public class ConfigStore {
    private final ObjectMapper mapper;
    private final Path path;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    public ConfigStore(
            ObjectMapper mapper,
            @Value("${alarm.config.path:data/config.json}") String configPath
    ) {
        this.mapper = mapper;
        this.path = Path.of(configPath);
    }

    public AppConfig load() {
        // Use write lock to avoid read->write lock upgrade deadlocks
        // when bootstrapping a missing/empty config file.
        lock.writeLock().lock();
        try {
            if (!Files.exists(path)) {
                AppConfig cfg = new AppConfig();
                persistLocked(cfg);
                return cfg;
            }
            byte[] raw = Files.readAllBytes(path);
            if (raw.length == 0) {
                AppConfig cfg = new AppConfig();
                persistLocked(cfg);
                return cfg;
            }
            return mapper.readValue(raw, AppConfig.class);
        } catch (Exception e) {
            // If config is broken, keep service running with defaults.
            return new AppConfig();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public AppConfig save(AppConfig config) {
        lock.writeLock().lock();
        try {
            persistLocked(config);
            return config;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to persist config: " + path, e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void persistLocked(AppConfig config) throws IOException {
        ensureParentDir();
        byte[] raw = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(config);

        Path tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
        Files.write(tmp, raw);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicNotSupported) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void ensureParentDir() throws IOException {
        Path parent = path.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }
    }
}

