package app.alarm.sip;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class SipRegistrationStatus {
    private boolean configured;
    private boolean linphoneInstalled;
    private boolean ok;
    private Integer registered; // 1, 0, -1, or null if unknown

    private long lastAttemptAtMs;
    private long lastSuccessAtMs;

    private String message;
    private String rawStatus;
    private String proxyList;
    private String proxyShowDefault;
    private String statesProxies;

    public SipRegistrationStatus() {
    }

    public boolean isConfigured() {
        return configured;
    }

    public void setConfigured(boolean configured) {
        this.configured = configured;
    }

    public boolean isLinphoneInstalled() {
        return linphoneInstalled;
    }

    public void setLinphoneInstalled(boolean linphoneInstalled) {
        this.linphoneInstalled = linphoneInstalled;
    }

    public boolean isOk() {
        return ok;
    }

    public void setOk(boolean ok) {
        this.ok = ok;
    }

    public Integer getRegistered() {
        return registered;
    }

    public void setRegistered(Integer registered) {
        this.registered = registered;
    }

    public long getLastAttemptAtMs() {
        return lastAttemptAtMs;
    }

    public void setLastAttemptAtMs(long lastAttemptAtMs) {
        this.lastAttemptAtMs = lastAttemptAtMs;
    }

    public long getLastSuccessAtMs() {
        return lastSuccessAtMs;
    }

    public void setLastSuccessAtMs(long lastSuccessAtMs) {
        this.lastSuccessAtMs = lastSuccessAtMs;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public String getRawStatus() {
        return rawStatus;
    }

    public void setRawStatus(String rawStatus) {
        this.rawStatus = rawStatus;
    }

    public String getProxyList() {
        return proxyList;
    }

    public void setProxyList(String proxyList) {
        this.proxyList = proxyList;
    }

    public String getProxyShowDefault() {
        return proxyShowDefault;
    }

    public void setProxyShowDefault(String proxyShowDefault) {
        this.proxyShowDefault = proxyShowDefault;
    }

    public String getStatesProxies() {
        return statesProxies;
    }

    public void setStatesProxies(String statesProxies) {
        this.statesProxies = statesProxies;
    }
}

