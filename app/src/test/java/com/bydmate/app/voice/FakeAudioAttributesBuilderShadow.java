package com.bydmate.app.voice;

import android.media.AudioAttributes;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadow.api.Shadow;

/**
 * U2 test shadow: records the legacy stream type passed to {@code AudioAttributes.Builder}, so
 * engine route tests can assert the 14-vs-17 stream identity. The derived usage alone is not
 * enough: on Robolectric both BYD streams map to {@code USAGE_UNKNOWN} (0), which would make a
 * "wrong stream" regression pass.
 */
@Implements(AudioAttributes.Builder.class)
public class FakeAudioAttributesBuilderShadow {
    public static final List<Integer> legacyStreams = new ArrayList<>();

    @RealObject AudioAttributes.Builder realBuilder;

    public static void reset() {
        legacyStreams.clear();
    }

    @Resetter
    public static void resetter() {
        reset();
    }

    @Implementation
    @SuppressWarnings("deprecation")
    protected AudioAttributes.Builder setLegacyStreamType(int streamType) {
        legacyStreams.add(streamType);
        return Shadow.directlyOn(realBuilder, AudioAttributes.Builder.class).setLegacyStreamType(streamType);
    }
}
