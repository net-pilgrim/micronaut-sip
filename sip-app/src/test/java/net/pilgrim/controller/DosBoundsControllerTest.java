package net.pilgrim.controller;

import net.pilgrim.netann.service.AnnouncementAudioLoader;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Adversarial unit tests verifying DoS / OOM upper bounds in sip-app controllers and loaders (Issue #16).
 */
class DosBoundsControllerTest {

    @Test
    void testEarlyMediaRingbackToneBoundsOverflowAndNegative() {
        byte[] huge = EarlyMediaController.generateRingbackTone(200_000_000);
        assertEquals((8000L * EarlyMediaController.MAX_EARLY_MEDIA_DURATION_MS / 1000L) * 2L, huge.length);

        byte[] negative = EarlyMediaController.generateRingbackTone(-1000);
        assertEquals(0, negative.length);
    }

    @Test
    void testAnnouncementToneBoundsOverflowAndNegative() {
        byte[] huge = AnnouncementAudioLoader.generateTone(440, 99_999_999);
        assertEquals((8000L * AnnouncementAudioLoader.MAX_TONE_DURATION_MS / 1000L) * 2L, huge.length);

        byte[] negative = AnnouncementAudioLoader.generateTone(440, -1000);
        assertEquals(0, negative.length);
    }
}
