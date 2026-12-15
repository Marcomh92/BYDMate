package com.bydmate.app.voice;

import android.media.ToneGenerator;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;

/**
 * U2 test shadow: records every ToneGenerator construction and tone, and can script a
 * stream-type rejection so the VoiceEarcon STREAM_MUSIC fallback is exercisable on the JVM.
 */
@Implements(ToneGenerator.class)
public class FakeToneGeneratorShadow {
    public record Construction(int stream, int volume) {}
    public record Tone(int type, int durationMs) {}

    public static final List<Construction> constructions = new ArrayList<>();
    public static final List<Tone> tones = new ArrayList<>();
    public static final Set<Integer> failStreams = new HashSet<>();

    public static void reset() {
        constructions.clear();
        tones.clear();
        failStreams.clear();
    }

    @Resetter
    public static void resetter() {
        reset();
    }

    @Implementation
    protected void __constructor__(int streamType, int volume) {
        // Record first: a rejected attempt still proves the primary route was tried.
        constructions.add(new Construction(streamType, volume));
        if (failStreams.contains(streamType)) {
            throw new RuntimeException("stream " + streamType + " rejected");
        }
    }

    @Implementation
    protected boolean startTone(int toneType, int durationMs) {
        tones.add(new Tone(toneType, durationMs));
        return true;
    }

    @Implementation
    protected void release() {}
}
