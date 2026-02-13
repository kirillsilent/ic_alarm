package app.alarm.linphone;

import io.micronaut.core.annotation.Introspected;

import java.util.ArrayList;
import java.util.List;

@Introspected
public class LinphoneDevices {
    private List<IndexedDevice> soundcards = new ArrayList<>();
    private List<IndexedDevice> webcams = new ArrayList<>();

    public LinphoneDevices() {
    }

    public List<IndexedDevice> getSoundcards() {
        return soundcards;
    }

    public void setSoundcards(List<IndexedDevice> soundcards) {
        this.soundcards = soundcards;
    }

    public List<IndexedDevice> getWebcams() {
        return webcams;
    }

    public void setWebcams(List<IndexedDevice> webcams) {
        this.webcams = webcams;
    }
}

