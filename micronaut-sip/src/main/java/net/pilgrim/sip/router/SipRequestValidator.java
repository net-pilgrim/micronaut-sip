package net.pilgrim.sip.router;

import net.pilgrim.sip.metrics.SipMetrics;
import net.pilgrim.sip.model.SipHeaders;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Performs RFC 3261 §8.2 mandatory header validation, {@code Require} extension validation,
 * and RFC 3262 {@code PRACK} {@code RAck} header parsing.
 */
final class SipRequestValidator {

    private static final Logger LOG = LoggerFactory.getLogger(SipRequestValidator.class);
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of("replaces", "100rel");

    record ParsedRack(long rseq, long cseqNumber, String method) {}

    record RackValidation(ParsedRack parsed, SipResponse errorResponse) {
        boolean isValid() {
            return errorResponse == null;
        }
    }

    private final SipMetrics metrics;

    SipRequestValidator(SipMetrics metrics) {
        this.metrics = metrics != null ? metrics : SipMetrics.NOOP;
    }

    /**
     * Validates mandatory RFC 3261 headers and Require option tags.
     *
     * @return an error response to emit (or {@code Optional.empty()} if the request is valid;
     *         for invalid {@code ACK}, returns an empty response signal via {@link ValidationResult})
     */
    ValidationResult validate(SipRequest request) {
        if (request.getSipVersion() != null
                && !net.pilgrim.sip.model.SipMessage.SIP_VERSION_2_0.equalsIgnoreCase(request.getSipVersion())) {
            LOG.warn("Rejecting SIP request with unsupported version '{}': {} (Call-ID: {})",
                    request.getSipVersion(), request.getMethodName(), request.getCallId());
            metrics.requestRejected("version_not_supported");
            SipResponse err = request.getMethod() != SipMethod.ACK
                    ? SipResponse.versionNotSupported(request)
                    : null;
            return ValidationResult.rejected(err);
        }

        if (isBlank(request.getTo())
                || isBlank(request.getFrom())
                || isBlank(request.getCallId())
                || isBlank(request.getCSeq())
                || request.getHeaders().get(SipHeaders.VIA) == null) {
            LOG.warn("Rejecting malformed SIP request (missing mandatory headers): {} (Call-ID: {})",
                    request.getMethod(), request.getCallId());
            metrics.requestRejected("missing_mandatory_headers");
            SipResponse err = request.getMethod() != SipMethod.ACK
                    ? SipResponse.badRequest(request, "Missing mandatory RFC 3261 header (To, From, Call-ID, CSeq, Via)")
                    : null;
            return ValidationResult.rejected(err);
        }

        if (request.getHeaders().contains(SipHeaders.REQUIRE)) {
            String requireVal = request.getHeaders().get(SipHeaders.REQUIRE);
            List<String> unsupported = getUnsupportedExtensions(requireVal);
            if (!unsupported.isEmpty()) {
                String unsupportedStr = String.join(", ", unsupported);
                LOG.info("Rejecting SIP request with unsupported Require option(s): {}", unsupportedStr);
                metrics.requestRejected("unsupported_extension");
                SipResponse err = request.getMethod() != SipMethod.ACK
                        ? SipResponse.badExtension(request, unsupportedStr)
                        : null;
                return ValidationResult.rejected(err);
            }
        }

        return ValidationResult.VALID;
    }

    RackValidation parseRackHeader(SipRequest request) {
        String rack = request.getHeaders().get(SipHeaders.RACK);
        if (rack == null || rack.isBlank()) {
            LOG.warn("PRACK request missing RAck header (Call-ID: {})", request.getCallId());
            metrics.requestRejected("missing_rack");
            return new RackValidation(null, SipResponse.badRequest(request, "Missing RAck header"));
        }
        String[] rackParts = rack.trim().split("\\s+");
        if (rackParts.length < 3) {
            LOG.warn("PRACK request has malformed RAck header '{}' (Call-ID: {})", rack, request.getCallId());
            metrics.requestRejected("malformed_rack");
            return new RackValidation(null, SipResponse.badRequest(request, "Malformed RAck header"));
        }
        try {
            long rackRSeq = Long.parseLong(rackParts[0]);
            long rackCSeq = Long.parseLong(rackParts[1]);
            return new RackValidation(new ParsedRack(rackRSeq, rackCSeq, rackParts[2]), null);
        } catch (NumberFormatException e) {
            LOG.warn("PRACK request has invalid numbers in RAck header '{}' (Call-ID: {})", rack, request.getCallId());
            metrics.requestRejected("malformed_rack_numbers");
            return new RackValidation(null, SipResponse.badRequest(request, "Invalid numbers in RAck header"));
        }
    }

    private static List<String> getUnsupportedExtensions(String requireHeader) {
        if (requireHeader == null || requireHeader.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<String> unsupported = new ArrayList<>();
        for (String part : requireHeader.split(",")) {
            String tag = part.trim().toLowerCase(Locale.ROOT);
            if (!tag.isEmpty() && !SUPPORTED_EXTENSIONS.contains(tag)) {
                unsupported.add(part.trim());
            }
        }
        return unsupported;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    record ValidationResult(boolean valid, SipResponse errorResponse) {
        static final ValidationResult VALID = new ValidationResult(true, null);

        static ValidationResult rejected(SipResponse errorResponse) {
            return new ValidationResult(false, errorResponse);
        }
    }
}
