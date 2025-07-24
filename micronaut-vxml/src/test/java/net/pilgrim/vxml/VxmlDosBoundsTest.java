package net.pilgrim.vxml;

import net.pilgrim.vxml.grammar.GrammarMatchResult;
import net.pilgrim.vxml.grammar.srgs.SrgsGrammar;
import net.pilgrim.vxml.grammar.srgs.SrgsGrammarParser;
import net.pilgrim.vxml.grammar.srgs.SrgsMatcher;
import net.pilgrim.vxml.runtime.VxmlAudioProcessor;
import net.pilgrim.vxml.speech.ToneGenerator;
import net.pilgrim.vxml.storage.ToneProtocolHandler;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Adversarial unit tests verifying DoS / OOM upper bounds for Issue #16.
 */
class VxmlDosBoundsTest {

    @Test
    void testToneGeneratorBoundsOverflowAndNegative() {
        byte[] huge = ToneGenerator.generateTone(440, 99_999_999);
        assertEquals((8000L * ToneGenerator.MAX_TONE_DURATION_MS / 1000L) * 2L, huge.length);

        byte[] negative = ToneGenerator.generateTone(440, -5000);
        assertEquals(0, negative.length);
    }

    @Test
    void testToneProtocolHandlerBoundsHugeDuration() throws Exception {
        ToneProtocolHandler handler = new ToneProtocolHandler();
        byte[] audio = handler.read(URI.create("tone:440,99999999"));
        assertTrue(audio.length > 0);
        assertTrue(audio.length <= (8000L * ToneGenerator.MAX_TONE_DURATION_MS / 1000L) * 2L);
    }

    @Test
    void testAudioProcessorCapsBreakRepeatAndSpeed() {
        byte[] silence = VxmlAudioProcessor.generateSilenceMs(10_000_000L);
        assertEquals(VxmlAudioProcessor.MAX_BREAK_DURATION_MS * VxmlAudioProcessor.BYTES_PER_MS, silence.length);

        byte[] sample = new byte[1000];
        byte[] repeated = VxmlAudioProcessor.applyRepeat(sample, 1_000_000);
        assertEquals(1000 * VxmlAudioProcessor.MAX_REPEAT_COUNT, repeated.length);

        byte[] slowed = VxmlAudioProcessor.applySpeed(sample, 0.0001);
        // Min speed 0.25 -> at most 4x expansion
        assertEquals(4000, slowed.length);
    }

    @Test
    void testSrgsMatcherCapsCartesianExpansionBomb() {
        StringBuilder oneOf = new StringBuilder("<one-of>");
        for (int d = 0; d < 10; d++) {
            oneOf.append("<item>").append(d).append("</item>");
        }
        oneOf.append("</one-of>");

        // 10^6 = 1,000,000 Cartesian combinations if unbounded
        String srgsXml = "<grammar root=\"pin\" mode=\"dtmf\"><rule id=\"pin\">"
                + oneOf.toString().repeat(6)
                + "</rule></grammar>";

        SrgsGrammar grammar = new SrgsGrammarParser().parse(srgsXml, "dtmf");
        SrgsMatcher matcher = new SrgsMatcher();

        GrammarMatchResult res = matcher.match(grammar, "000", false);
        assertTrue(res.isIncomplete() || res.isNoMatch());
    }
}
