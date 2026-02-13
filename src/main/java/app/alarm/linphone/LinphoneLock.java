package app.alarm.linphone;

/**
 * A single global lock for all interactions with linphonecsh/linphonec daemon.
 *
 * Why: we have multiple services (device apply, SIP registration, test calls)
 * that can run concurrently and execute `linphonecsh init/exit/register/...`.
 * Without a shared lock, one component may reset the daemon while another is dialing.
 */
public final class LinphoneLock {
    public static final Object LOCK = new Object();

    private LinphoneLock() {
    }
}

