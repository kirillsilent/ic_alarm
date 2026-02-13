package app.alarm.model;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class AppConfig {
    private SipConfig sip;
    private DeviceConfig devices;
    private NetworkConfig network;

    public AppConfig() {
        this.sip = new SipConfig();
        this.devices = new DeviceConfig();
        this.network = new NetworkConfig();
    }

    public SipConfig getSip() {
        return sip;
    }

    public void setSip(SipConfig sip) {
        this.sip = sip;
    }

    public DeviceConfig getDevices() {
        return devices;
    }

    public void setDevices(DeviceConfig devices) {
        this.devices = devices;
    }

    public NetworkConfig getNetwork() {
        return network;
    }

    public void setNetwork(NetworkConfig network) {
        this.network = network;
    }
}

