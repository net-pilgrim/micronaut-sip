package net.pilgrim.vxml.speech;

import net.pilgrim.vxml.ast.VxmlSpeaker;
import reactor.core.publisher.Mono;

/**
 * Pluggable client SPI for VoiceXML 3.0 Speaker Identification &amp; Verification (SIV).
 */
public interface SpeakerVerificationClient {

    Mono<SpeakerVerificationResult> process(byte[] pcmAudio, VxmlSpeaker.Mode mode, String claimant, double threshold);

    record SpeakerVerificationResult(
            String decision,
            double score,
            String claimant
    ) {
        public static SpeakerVerificationResult accepted(String claimant, double score) {
            return new SpeakerVerificationResult("accepted", score, claimant);
        }

        public static SpeakerVerificationResult rejected(String claimant, double score) {
            return new SpeakerVerificationResult("rejected", score, claimant);
        }

        public static SpeakerVerificationResult enrolled(String claimant, double score) {
            return new SpeakerVerificationResult("enrolled", score, claimant);
        }
    }
}
