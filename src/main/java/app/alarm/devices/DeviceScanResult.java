package app.alarm.devices;

import io.micronaut.core.annotation.Introspected;

import java.util.ArrayList;
import java.util.List;

@Introspected
public class DeviceScanResult {
    private List<DeviceOption> cameras = new ArrayList<>();
    private List<DeviceOption> microphones = new ArrayList<>();
    private List<DeviceOption> speakers = new ArrayList<>();

    public DeviceScanResult() {
    }

    public List<DeviceOption> getCameras() {
        return cameras;
    }

    public void setCameras(List<DeviceOption> cameras) {
        this.cameras = cameras;
    }

    public List<DeviceOption> getMicrophones() {
        return microphones;
    }

    public void setMicrophones(List<DeviceOption> microphones) {
        this.microphones = microphones;
    }

    public List<DeviceOption> getSpeakers() {
        return speakers;
    }

    public void setSpeakers(List<DeviceOption> speakers) {
        this.speakers = speakers;
    }
}

