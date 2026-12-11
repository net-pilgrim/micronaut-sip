package net.pilgrim.vxml.runtime;

import net.pilgrim.vxml.ast.*;

import java.util.ArrayList;
import java.util.List;

/**
 * Resolves W3C VoiceXML hierarchical {@code <catch>} handlers across item, form, and document scopes
 * using specificity and occurrence-count matching rules.
 */
final class VxmlEventDispatcher {

    private final VxmlScopeManager scopes;

    VxmlEventDispatcher(VxmlScopeManager scopes) {
        this.scopes = scopes;
    }

    VxmlCatch findBestCatch(String eventName,
                            int actualCount,
                            VxmlField activeField,
                            VxmlRecord activeRecord,
                            VxmlTransfer activeTransfer,
                            VxmlSubdialog activeSubdialog,
                            VxmlSpeaker activeSpeaker,
                            VxmlForm currentForm,
                            VxmlDocument currentDoc) {
        List<List<VxmlCatch>> catchScopes = new ArrayList<>();
        if (activeField != null && !activeField.getCatches().isEmpty()) {
            catchScopes.add(activeField.getCatches());
        } else if (activeRecord != null && !activeRecord.getCatches().isEmpty()) {
            catchScopes.add(activeRecord.getCatches());
        } else if (activeTransfer != null && !activeTransfer.getCatches().isEmpty()) {
            catchScopes.add(activeTransfer.getCatches());
        } else if (activeSubdialog != null && !activeSubdialog.getCatches().isEmpty()) {
            catchScopes.add(activeSubdialog.getCatches());
        } else if (activeSpeaker != null && !activeSpeaker.getCatches().isEmpty()) {
            catchScopes.add(activeSpeaker.getCatches());
        }
        if (currentForm != null && !currentForm.getCatches().isEmpty()) {
            catchScopes.add(currentForm.getCatches());
        }
        if (currentDoc != null && !currentDoc.getCatches().isEmpty()) {
            catchScopes.add(currentDoc.getCatches());
        }

        for (List<VxmlCatch> scopeCatches : catchScopes) {
            VxmlCatch best = selectBestCatchInScope(scopeCatches, eventName, actualCount);
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private VxmlCatch selectBestCatchInScope(List<VxmlCatch> catches, String eventName, int actualCount) {
        VxmlCatch best = null;
        int bestSpecificity = -1;
        int bestCount = -1;

        for (VxmlCatch c : catches) {
            if (!c.matchesEvent(eventName)) continue;
            if (c.getCount() > actualCount) continue;
            if (!scopes.evalCondition(c.getCond())) continue;

            int specificity = computeEventSpecificity(c, eventName);
            if (specificity > bestSpecificity || (specificity == bestSpecificity && c.getCount() > bestCount)) {
                best = c;
                bestSpecificity = specificity;
                bestCount = c.getCount();
            }
        }
        return best;
    }

    private int computeEventSpecificity(VxmlCatch catchHandler, String eventName) {
        if (catchHandler.getEvents().isEmpty()) {
            return 0;
        }
        int maxSpec = 0;
        for (String pattern : catchHandler.getEvents()) {
            if (pattern.equals(eventName)) {
                return 1000 + pattern.length();
            }
            if (".".equals(pattern) || "*".equals(pattern)) {
                maxSpec = Math.max(maxSpec, 1);
            } else if (eventName.startsWith(pattern + ".")) {
                maxSpec = Math.max(maxSpec, 10 + pattern.length());
            }
        }
        return maxSpec;
    }
}
