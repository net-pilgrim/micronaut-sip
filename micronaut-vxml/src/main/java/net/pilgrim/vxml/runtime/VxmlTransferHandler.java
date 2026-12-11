package net.pilgrim.vxml.runtime;

import net.pilgrim.vxml.ast.VxmlTransfer;

/**
 * Pluggable handler for VoiceXML 2.1 / 3.0 {@code <transfer>} telephony call transfers
 * (blind, bridge, and consultation).
 */
@FunctionalInterface
public interface VxmlTransferHandler {

    TransferResult execute(TransferRequest request);

    record TransferRequest(
            String callId,
            String destination,
            VxmlTransfer.Type type,
            long connectTimeoutMs,
            long maxTimeMs,
            String aai
    ) {}

    record TransferResult(
            String outcome,
            long durationMs,
            String utterance,
            String inputMode,
            String errorEvent
    ) {
        public static TransferResult completed(String outcome, long durationMs) {
            return new TransferResult(outcome, durationMs, null, null, null);
        }

        public static TransferResult transferred() {
            return new TransferResult("transferred", 0L, null, null, null);
        }

        public static TransferResult error(String errorEvent) {
            return new TransferResult("unknown", 0L, null, null, errorEvent);
        }

        public boolean isError() {
            return errorEvent != null && !errorEvent.isBlank();
        }
    }

    VxmlTransferHandler DEFAULT = request -> {
        if (request.type() == VxmlTransfer.Type.BLIND) {
            return TransferResult.transferred();
        }
        return TransferResult.completed("far_end_disconnect", 0L);
    };
}
