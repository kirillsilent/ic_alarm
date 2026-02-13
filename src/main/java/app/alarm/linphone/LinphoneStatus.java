package app.alarm.linphone;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class LinphoneStatus {
    private boolean installed;
    private String linphonecshPath;
    private String linphonecVersion;

    public LinphoneStatus() {
    }

    public LinphoneStatus(boolean installed, String linphonecshPath, String linphonecVersion) {
        this.installed = installed;
        this.linphonecshPath = linphonecshPath;
        this.linphonecVersion = linphonecVersion;
    }

    public boolean isInstalled() {
        return installed;
    }

    public void setInstalled(boolean installed) {
        this.installed = installed;
    }

    public String getLinphonecshPath() {
        return linphonecshPath;
    }

    public void setLinphonecshPath(String linphonecshPath) {
        this.linphonecshPath = linphonecshPath;
    }

    public String getLinphonecVersion() {
        return linphonecVersion;
    }

    public void setLinphonecVersion(String linphonecVersion) {
        this.linphonecVersion = linphonecVersion;
    }
}

