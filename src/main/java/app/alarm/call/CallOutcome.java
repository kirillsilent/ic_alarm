package app.alarm.call;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class CallOutcome {
    private boolean ok;
    private String message;

    public CallOutcome() {
    }

    public CallOutcome(boolean ok, String message) {
        this.ok = ok;
        this.message = message;
    }

    public static CallOutcome ok(String message) {
        return new CallOutcome(true, message);
    }

    public static CallOutcome fail(String message) {
        return new CallOutcome(false, message);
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

