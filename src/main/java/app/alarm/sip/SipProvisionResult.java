package app.alarm.sip;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class SipProvisionResult {
    private String account;
    private String password;
    private String upstreamUrl;

    public SipProvisionResult() {
    }

    public SipProvisionResult(String account, String password, String upstreamUrl) {
        this.account = account;
        this.password = password;
        this.upstreamUrl = upstreamUrl;
    }

    public String getAccount() {
        return account;
    }

    public void setAccount(String account) {
        this.account = account;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getUpstreamUrl() {
        return upstreamUrl;
    }

    public void setUpstreamUrl(String upstreamUrl) {
        this.upstreamUrl = upstreamUrl;
    }
}

