package net.pilgrim.sip.transport;

import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.model.ViaHeader;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Routes incoming SIP responses to registered reactive client transaction listeners.
 * Matches by Via branch (case-insensitive per RFC 3261 §7.3.1/§17.1.3) or Call-ID.
 */
@Singleton
public class SipResponseRouter {

    private static final Logger LOG = LoggerFactory.getLogger(SipResponseRouter.class);

    private final Map<String, Consumer<SipResponse>> listeners = new ConcurrentHashMap<>();

    public void registerListener(String transactionKey, Consumer<SipResponse> listener) {
        if (transactionKey != null && listener != null) {
            listeners.put(normalizeKey(transactionKey), listener);
        }
    }

    public void unregisterListener(String transactionKey) {
        if (transactionKey != null) {
            listeners.remove(normalizeKey(transactionKey));
        }
    }

    public boolean handleResponse(SipResponse response) {
        String branch = extractTransactionKey(response);
        String cseqMethod = extractCSeqMethod(response);

        // 1. Match by branch:method (RFC 3261 §17.1.3, case-insensitive)
        if (branch != null && cseqMethod != null) {
            String typedKey = normalizeKey(branch + ":" + cseqMethod);
            Consumer<SipResponse> listener = listeners.get(typedKey);
            if (listener != null) {
                listener.accept(response);
                return true;
            }
        }

        // 2. Match by branch alone
        if (branch != null) {
            Consumer<SipResponse> listener = listeners.get(normalizeKey(branch));
            if (listener != null) {
                listener.accept(response);
                return true;
            }
        }

        // 3. Fallback to Call-ID lookup
        String callId = response.getCallId();
        if (callId != null) {
            Consumer<SipResponse> listener = listeners.get(normalizeKey(callId));
            if (listener != null) {
                listener.accept(response);
                return true;
            }
        }

        LOG.warn("No active transaction found for incoming SIP response: {} {} (Call-ID: {})",
                response.getStatusCode(), response.getReasonPhrase(), response.getCallId());
        return false;
    }

    public static String extractTransactionKey(SipResponse response) {
        String via = response.getVia();
        if (via == null || via.isBlank()) {
            return null;
        }
        try {
            String branch = ViaHeader.parse(via).getBranch();
            if (branch != null && !branch.isBlank()) {
                return branch.trim();
            }
        } catch (Exception ignored) {
            // Fallback for malformed Via lines
            String lower = via.toLowerCase(Locale.ROOT);
            int branchIdx = lower.indexOf("branch=");
            if (branchIdx != -1) {
                int end = via.indexOf(';', branchIdx);
                int comma = via.indexOf(',', branchIdx);
                int stop = (end != -1 && comma != -1) ? Math.min(end, comma) : Math.max(end, comma);
                String branch = (stop != -1) ? via.substring(branchIdx + 7, stop) : via.substring(branchIdx + 7);
                return branch.trim();
            }
        }
        return null;
    }

    public static String extractCSeqMethod(SipResponse response) {
        String cseq = response.getCSeq();
        if (cseq != null) {
            int space = cseq.trim().indexOf(' ');
            if (space != -1) {
                return cseq.trim().substring(space + 1).trim();
            }
        }
        return null;
    }

    public int getActiveListenerCount() {
        return listeners.size();
    }

    public boolean hasListener(String key) {
        return key != null && listeners.containsKey(normalizeKey(key));
    }

    private static String normalizeKey(String key) {
        return key.trim().toLowerCase(Locale.ROOT);
    }
}
