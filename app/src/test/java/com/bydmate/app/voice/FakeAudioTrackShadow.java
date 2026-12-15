package com.bydmate.app.voice;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;

/**
 * U2 test shadow: records every AudioTrack construction (candidate attributes, format, buffer),
 * the applied gain and releases, and scripts candidate failures — uninitialized tracks or
 * thrown rejections — so SherpaTtsEngine's candidate fallback is exercisable on the JVM.
 */
@Implements(AudioTrack.class)
public class FakeAudioTrackShadow {
    public record Construction(int usage, int sampleRate, int bufLen) {}

    public static final List<Construction> constructions = new ArrayList<>();
    public static final List<Float> volumes = new ArrayList<>();
    public static int releases = 0;
    public static int failNextConstructions = 0;
    public static final Queue<Integer> stateQueue = new ArrayDeque<>();
    private int instanceSampleRate;

    public static void reset() {
        constructions.clear();
        volumes.clear();
        releases = 0;
        failNextConstructions = 0;
        stateQueue.clear();
    }

    @Resetter
    public static void resetter() {
        reset();
    }

    @Implementation
    protected void __constructor__(
            AudioAttributes attributes, AudioFormat format, int bufferSizeInBytes, int mode, int sessionId) {
        instanceSampleRate = format.getSampleRate();
        constructions.add(new Construction(attributes.getUsage(), format.getSampleRate(), bufferSizeInBytes));
        if (failNextConstructions > 0) {
            failNextConstructions--;
            throw new RuntimeException("route rejected");
        }
    }

    @Implementation
    protected int getState() {
        Integer state = stateQueue.poll();
        return state != null ? state : AudioTrack.STATE_INITIALIZED;
    }

    @Implementation
    protected int setVolume(float gain) {
        volumes.add(gain);
        return AudioTrack.SUCCESS;
    }

    @Implementation
    protected void release() {
        releases++;
    }

    @Implementation
    protected int getSampleRate() {
        // Per-shadow-instance state: correct even if several tracks were constructed, unlike the
        // static "last construction" lookup this replaces.
        return instanceSampleRate;
    }

    @Implementation
    protected void setStartThresholdInFrames(int startThresholdInFrames) {
        // API 31+ path (`thresholdAdjustable` on modern SDKs): accept silently on the JVM.
    }

    @Implementation
    protected static int getMinBufferSize(int sampleRateInHz, int channelConfig, int audioFormat) {
        return 1024;
    }
}
