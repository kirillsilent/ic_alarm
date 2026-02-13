package app.alarm.linphone;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class LinphoneApplyResult {
    private boolean ok;
    private String message;

    public LinphoneApplyResult() {
    }

    public LinphoneApplyResult(boolean ok, String message) {
        this.ok = ok;
        this.message = message;
    }

    public static LinphoneApplyResult ok(String msg) {
        return new LinphoneApplyResult(true, msg);
    }

    public static LinphoneApplyResult fail(String msg) {
        return new LinphoneApplyResult(false, msg);
    }

    public boolean isOk() {
        return ok;
    }

    public void setOk(boolean ok) {
        this.ok = ok;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}

