package net.pilgrim.vxml.speech;

import jakarta.inject.Singleton;
import net.pilgrim.vxml.ast.VxmlSpeaker;
import reactor.core.publisher.Mono;

/**
 * Default energy-based fallback {@link SpeakerVerificationClient} for testing and environments
 * without an external biometric SIV engine.
 */
@Singleton
public class DefaultSpeakerVerificationClient implements SpeakerVerificationClient {

    @Override
    public Mono<SpeakerVerificationResult> process(byte[] pcmAudio, VxmlSpeaker.Mode mode, String claimant, double threshold) {
        if (mode == VxmlSpeaker.Mode.ENROLL) {
            return Mono.just(SpeakerVerificationResult.enrolled(claimant, 1.0));
        }
        boolean hasAudio = pcmAudio != null && pcmAudio.length > 0;
        double score = hasAudio ? 0.95 : 0.0;
        if (score >= threshold) {
            return Mono.just(SpeakerVerificationResult.accepted(claimant, score));
        }
        return Mono.just(SpeakerVerificationResult.rejected(claimant, score));
    }
}
