package app.alarm.call;

import app.alarm.model.SipConfig;
import app.alarm.model.DeviceConfig;

public interface VideoCallService {
    CallOutcome start(SipConfig sipConfig, DeviceConfig devices);
    CallOutcome hangup();
    CallOutcome shutdown();
}

