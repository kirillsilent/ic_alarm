package app.alarm.model;

import io.micronaut.core.annotation.Introspected;

@Introspected
public class DeviceConfig {
    private String camera;
    private String microphone;
    private String speaker;
    /** Громкость динамика в dB (Linphone playback_gain_db). null = использовать значение из yml. */
    private Double playbackGainDb;

    public DeviceConfig() {
    }

    public String getCamera() {
        return camera;
    }

    public void setCamera(String camera) {
        this.camera = camera;
    }

    public String getMicrophone() {
        return microphone;
    }

    public void setMicrophone(String microphone) {
        this.microphone = microphone;
    }

    public String getSpeaker() {
        return speaker;
    }

    public void setSpeaker(String speaker) {
        this.speaker = speaker;
    }

    public Double getPlaybackGainDb() {
        return playbackGainDb;
    }

    public void setPlaybackGainDb(Double playbackGainDb) {
        this.playbackGainDb = playbackGainDb;
    }
}

