package app.alarm.model;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class SipConfig {
    /**
     * Base host (and optional port) used both for provisioning and SIP domain.
     * Examples: "sip.example.com", "10.0.0.5:8081"
     */
    private String server;

    private String username;
    private String password;

    /** Who to call on alarm. Can be a plain number or full sip uri. */
    private String operator;

    public SipConfig() {
    }

    public String getServer() {
        return server;
    }

    public void setServer(String server) {
        this.server = server;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getOperator() {
        return operator;
    }

    public void setOperator(String operator) {
        this.operator = operator;
    }
}

