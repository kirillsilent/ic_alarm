package app.alarm.devices;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class DeviceOption {
    private String id;
    private String label;

    public DeviceOption() {
    }

    public DeviceOption(String id, String label) {
        this.id = id;
        this.label = label;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }
}

