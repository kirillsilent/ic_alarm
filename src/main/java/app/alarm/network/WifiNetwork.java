package app.alarm.network;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class WifiNetwork {
    private String ssid;
    private int signal;
    private String security;
    private boolean active;

    public WifiNetwork() {}

    public WifiNetwork(String ssid, int signal, String security, boolean active) {
        this.ssid = ssid;
        this.signal = signal;
        this.security = security;
        this.active = active;
    }

    public String getSsid() {
        return ssid;
    }

    public void setSsid(String ssid) {
        this.ssid = ssid;
    }

    public int getSignal() {
        return signal;
    }

    public void setSignal(int signal) {
        this.signal = signal;
    }

    public String getSecurity() {
        return security;
    }

    public void setSecurity(String security) {
        this.security = security;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }
}
