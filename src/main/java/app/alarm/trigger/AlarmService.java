package app.alarm.trigger;

import app.alarm.call.CallOutcome;
import app.alarm.call.VideoCallService;
import app.alarm.model.AppConfig;
import app.alarm.store.ConfigStore;

import javax.inject.Singleton;

@Singleton
public class AlarmService {
    private final ConfigStore store;
    private final VideoCallService calls;

    public AlarmService(ConfigStore store, VideoCallService calls) {
        this.store = store;
        this.calls = calls;
    }

    public CallOutcome fire() {
        AppConfig cfg = store.load();
        return calls.start(cfg.getSip(), cfg.getDevices());
    }
}

