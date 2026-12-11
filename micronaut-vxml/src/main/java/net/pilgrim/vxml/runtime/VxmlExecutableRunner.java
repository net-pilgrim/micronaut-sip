package net.pilgrim.vxml.runtime;

import net.pilgrim.vxml.ast.*;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.media.VxmlMedia;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

/**
 * Executes VoiceXML executable content blocks ({@code <assign>}, {@code <var>}, {@code <data>},
 * {@code <script>}, {@code <if>}, {@code <foreach>}, {@code <prompt>}, {@code <media>},
 * {@code <goto>}, {@code <exit>}, {@code <disconnect>}, {@code <return>}, {@code <throw>},
 * {@code <send>}, {@code <cancel>}, {@code <clear>}) asynchronously without blocking threads.
 */
final class VxmlExecutableRunner {

    private static final Logger LOG = LoggerFactory.getLogger(VxmlExecutableRunner.class);

    interface Host {
        String getCallId();
        String getCurrentDocUri();
        VxmlSession.State getState();
        VxmlMedia getMedia();
        void setState(VxmlSession.State newState);
        void emit(VxmlTraceEvent.Type type, Map<String, Object> attributes);
        boolean throwEvent(String eventName, String message);
        void setReturnInfo(String event, String message);
        void scheduleDelayedEvent(String sendId, String eventName, long delayMs);
        void cancelDelayedEvent(String sendId);
        void renderAndPlayPrompts(List<VxmlPrompt> prompts, boolean bargeIn, Runnable onFinished);
        void renderAndPlaySingleContent(VxmlPromptContent content, boolean bargeIn, Runnable onFinished);
        void terminate();
    }

    private final Host host;
    private final VxmlScopeManager scopes;
    private final VxmlDocumentLoader documentLoader;
    private final VxmlDfpFlowController dfpController;

    VxmlExecutableRunner(Host host,
                         VxmlScopeManager scopes,
                         VxmlDocumentLoader documentLoader,
                         VxmlDfpFlowController dfpController) {
        this.host = host;
        this.scopes = scopes;
        this.documentLoader = documentLoader;
        this.dfpController = dfpController;
    }

    boolean executeDataElement(VxmlData data, Map<String, Object> targetScope) {
        String resolvedSrc = scopes.resolveSrcOrExpr(data.getSrc(), data.getSrcExpr());
        if (resolvedSrc == null || resolvedSrc.isBlank()) {
            host.throwEvent("error.badfetch", "Missing src/srcexpr in <data>");
            return false;
        }
        String finalUri = documentLoader.resolveUri(host.getCurrentDocUri(), resolvedSrc);
        if (!data.getNamelist().isEmpty() && (finalUri.startsWith("http://") || finalUri.startsWith("https://"))) {
            StringBuilder query = new StringBuilder(finalUri.contains("?") ? "&" : "?");
            boolean first = true;
            for (String paramName : data.getNamelist()) {
                Object val = scopes.lookupVariable(paramName);
                if (!first) query.append('&');
                first = false;
                query.append(URLEncoder.encode(paramName, StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(val != null ? val.toString() : "", StandardCharsets.UTF_8));
            }
            finalUri = finalUri + query;
        }

        try {
            Document dom = documentLoader.loadXmlDom(finalUri);
            if (data.getName() != null && !data.getName().isBlank()) {
                targetScope.put(data.getName(), dom);
            }
            host.emit(VxmlTraceEvent.Type.DATA_FETCH, Map.of(
                    "name", data.getName() != null ? data.getName() : "",
                    "uri", finalUri));
            return true;
        } catch (Exception e) {
            LOG.warn("Failed fetching <data name='{}'> from '{}': {}", data.getName(), finalUri, e.getMessage());
            if (!host.throwEvent("error.badfetch", e.getMessage())) {
                host.terminate();
            }
            return false;
        }
    }

    boolean executeScriptElement(VxmlScript script, Map<String, Object> targetScope) {
        try {
            String code = script.getInlineContent();
            String resolvedSrc = scopes.resolveSrcOrExpr(script.getSrc(), script.getSrcExpr());
            if (resolvedSrc != null && !resolvedSrc.isBlank()) {
                String finalUri = documentLoader.resolveUri(host.getCurrentDocUri(), resolvedSrc);
                code = documentLoader.loadRawContent(finalUri);
                host.emit(VxmlTraceEvent.Type.SCRIPT_EXEC, Map.of("uri", finalUri));
            } else {
                host.emit(VxmlTraceEvent.Type.SCRIPT_EXEC, Map.of("inline", true));
            }
            VxmlScriptExecutor.execute(code, targetScope, scopes.dialogScope(), scopes.documentScope(), scopes.sessionScope());
            return true;
        } catch (Exception e) {
            LOG.warn("Failed executing <script>: {}", e.getMessage());
            if (!host.throwEvent("error.badfetch", e.getMessage())) {
                host.terminate();
            }
            return false;
        }
    }

    void executeAsync(List<VxmlExecutable> executables, int startIndex, Consumer<FlowControl> onComplete) {
        if (executables == null || startIndex >= executables.size()) {
            if (onComplete != null) {
                onComplete.accept(FlowControl.continueFlow());
            }
            return;
        }

        for (int i = startIndex; i < executables.size(); i++) {
            VxmlExecutable exec = executables.get(i);
            switch (exec) {
                case VxmlAssign assign -> scopes.assignVariable(assign.getName(), scopes.eval(assign.getExpr()));
                case VxmlVar var -> {
                    Object val = scopes.eval(var.getExpr());
                    scopes.dialogScope().put(var.getName(), val != null ? val : "");
                }
                case VxmlData data -> {
                    if (!executeDataElement(data, scopes.dialogScope())) {
                        if (onComplete != null) onComplete.accept(FlowControl.eventHandled());
                        return;
                    }
                }
                case VxmlScript script -> {
                    if (!executeScriptElement(script, scopes.dialogScope())) {
                        if (onComplete != null) onComplete.accept(FlowControl.eventHandled());
                        return;
                    }
                }
                case VxmlClear clear -> {
                    if (clear.getNamelist().isEmpty()) {
                        scopes.dialogScope().clear();
                        scopes.executedBlocks().clear();
                    } else {
                        for (String name : clear.getNamelist()) {
                            scopes.dialogScope().remove(name);
                        }
                    }
                }
                case VxmlGoto gotoNode -> {
                    if (onComplete != null) {
                        onComplete.accept(FlowControl.gotoTarget(resolveGotoTarget(gotoNode)));
                    }
                    return;
                }
                case VxmlExit exitNode -> {
                    if (exitNode.getNamelist() != null && !exitNode.getNamelist().isBlank()) {
                        scopes.captureNamelistVariables(Arrays.asList(exitNode.getNamelist().trim().split("\\s+")));
                    }
                    if (exitNode.getExpr() != null && !exitNode.getExpr().isBlank()) {
                        Object val = scopes.eval(exitNode.getExpr());
                        if (val != null) {
                            scopes.exitVariables().put("_expr", val);
                        }
                    }
                    if (onComplete != null) {
                        onComplete.accept(FlowControl.exit());
                    }
                    return;
                }
                case VxmlDisconnect discNode -> {
                    scopes.captureNamelistVariables(discNode.getNamelist());
                    host.emit(VxmlTraceEvent.Type.DISCONNECT, Map.of("namelist", discNode.getNamelist()));
                    if (host.throwEvent("connection.disconnect.hangup", "Disconnect executed")) {
                        if (onComplete != null) onComplete.accept(FlowControl.eventHandled());
                        return;
                    }
                    if (onComplete != null) {
                        onComplete.accept(FlowControl.exit());
                    }
                    return;
                }
                case VxmlReturn returnNode -> {
                    scopes.captureNamelistVariables(returnNode.getNamelist());
                    host.setReturnInfo(
                            scopes.resolveSrcOrExpr(returnNode.getEvent(), returnNode.getEventExpr()),
                            scopes.resolveSrcOrExpr(returnNode.getMessage(), returnNode.getMessageExpr()));
                    if (onComplete != null) {
                        onComplete.accept(FlowControl.returnSubdialog());
                    }
                    return;
                }
                case VxmlThrow throwNode -> {
                    String evName = scopes.resolveSrcOrExpr(throwNode.getEvent(), throwNode.getEventExpr());
                    String evMsg = scopes.resolveSrcOrExpr(throwNode.getMessage(), throwNode.getMessageExpr());
                    if (host.throwEvent(evName, evMsg)) {
                        if (onComplete != null) onComplete.accept(FlowControl.eventHandled());
                        return;
                    }
                    if (onComplete != null) onComplete.accept(FlowControl.exit());
                    return;
                }
                case VxmlSend sendNode -> {
                    String evName = scopes.resolveSrcOrExpr(sendNode.getEvent(), sendNode.getEventExpr());
                    if (!dfpController.forwardSend(sendNode, evName) && evName != null && !evName.isBlank()) {
                        long delayMs = VxmlRecord.parseDuration(sendNode.getDelay(), 0L);
                        if (delayMs > 0) {
                            host.scheduleDelayedEvent(sendNode.getSendId(), evName, delayMs);
                        } else {
                            host.throwEvent(evName, "");
                        }
                    }
                }
                case VxmlCancel cancelNode -> {
                    dfpController.cancelScheduledEvent(cancelNode.getSendId());
                    host.cancelDelayedEvent(cancelNode.getSendId());
                }
                case VxmlIf ifNode -> {
                    List<VxmlExecutable> branchExecs = resolveIfBranch(ifNode);
                    if (!branchExecs.isEmpty()) {
                        int nextIndex = i + 1;
                        executeAsync(branchExecs, 0, branchFlow -> {
                            if (branchFlow.isExit() || branchFlow.isGoto() || branchFlow.isReturn() || branchFlow.isEventHandled()) {
                                if (onComplete != null) onComplete.accept(branchFlow);
                            } else {
                                executeAsync(executables, nextIndex, onComplete);
                            }
                        });
                        return;
                    }
                }
                case VxmlForEach forEachNode -> {
                    List<Object> items = scopes.resolveIterable(scopes.eval(forEachNode.getArrayExpr()));
                    if (!items.isEmpty() && !forEachNode.getExecutables().isEmpty()) {
                        int nextIndex = i + 1;
                        executeForEachIteration(forEachNode, items, 0, loopFlow -> {
                            if (loopFlow.isExit() || loopFlow.isGoto() || loopFlow.isReturn() || loopFlow.isEventHandled()) {
                                if (onComplete != null) onComplete.accept(loopFlow);
                            } else {
                                executeAsync(executables, nextIndex, onComplete);
                            }
                        });
                        return;
                    }
                }
                case VxmlPrompt prompt -> {
                    int nextIndex = i + 1;
                    host.renderAndPlayPrompts(List.of(prompt), prompt.isBargeIn(), () -> {
                        if (host.getState() != VxmlSession.State.TERMINATED) {
                            host.setState(VxmlSession.State.RUNNING);
                            executeAsync(executables, nextIndex, onComplete);
                        }
                    });
                    return;
                }
                case VxmlMediaElement mediaEl -> {
                    int nextIndex = i + 1;
                    host.renderAndPlaySingleContent(mediaEl, true, () -> {
                        if (host.getState() != VxmlSession.State.TERMINATED) {
                            host.setState(VxmlSession.State.RUNNING);
                            executeAsync(executables, nextIndex, onComplete);
                        }
                    });
                    return;
                }
                case VxmlAudio _, VxmlCatch _, VxmlFilled _, VxmlNoInput _, VxmlNoMatch _, VxmlReprompt _, VxmlValue _ -> {
                    // handled structurally or via parent
                }
            }
        }

        if (onComplete != null) {
            onComplete.accept(FlowControl.continueFlow());
        }
    }

    private void executeForEachIteration(VxmlForEach node, List<Object> items, int itemIdx, Consumer<FlowControl> onLoopDone) {
        if (itemIdx >= items.size()) {
            if (onLoopDone != null) onLoopDone.accept(FlowControl.continueFlow());
            return;
        }
        Object itemVal = items.get(itemIdx);
        if (node.getItemName() != null && !node.getItemName().isBlank()) {
            scopes.dialogScope().put(node.getItemName(), itemVal != null ? itemVal : "");
        }
        executeAsync(node.getExecutables(), 0, flow -> {
            if (flow.isExit() || flow.isGoto() || flow.isReturn() || flow.isEventHandled()) {
                if (onLoopDone != null) onLoopDone.accept(flow);
            } else {
                executeForEachIteration(node, items, itemIdx + 1, onLoopDone);
            }
        });
    }

    private String resolveGotoTarget(VxmlGoto gotoNode) {
        if (gotoNode.getNextItem() != null && !gotoNode.getNextItem().isBlank()) {
            return "nextitem:" + gotoNode.getNextItem();
        }
        if (gotoNode.getExprItem() != null && !gotoNode.getExprItem().isBlank()) {
            Object itemVal = scopes.eval(gotoNode.getExprItem());
            if (itemVal != null && !itemVal.toString().isBlank()) {
                return "nextitem:" + itemVal;
            }
        }
        if (gotoNode.getExpr() != null && !gotoNode.getExpr().isBlank()) {
            Object uriVal = scopes.eval(gotoNode.getExpr());
            if (uriVal != null) {
                return uriVal.toString();
            }
        }
        return gotoNode.getNext();
    }

    private List<VxmlExecutable> resolveIfBranch(VxmlIf ifNode) {
        if (scopes.evalCondition(ifNode.getCond())) {
            return ifNode.getThenExecutables();
        }
        for (VxmlElseIf elseIf : ifNode.getElseIfs()) {
            if (scopes.evalCondition(elseIf.getCond())) {
                return elseIf.getExecutables();
            }
        }
        return ifNode.getElseExecutables();
    }

    static final class FlowControl {
        private final boolean isExit;
        private final boolean isReturn;
        private final boolean isEventHandled;
        private final String gotoTarget;

        private FlowControl(boolean isExit, boolean isReturn, boolean isEventHandled, String gotoTarget) {
            this.isExit = isExit;
            this.isReturn = isReturn;
            this.isEventHandled = isEventHandled;
            this.gotoTarget = gotoTarget;
        }

        static FlowControl continueFlow() { return new FlowControl(false, false, false, null); }
        static FlowControl exit() { return new FlowControl(true, false, false, null); }
        static FlowControl returnSubdialog() { return new FlowControl(false, true, false, null); }
        static FlowControl eventHandled() { return new FlowControl(false, false, true, null); }
        static FlowControl gotoTarget(String target) { return new FlowControl(false, false, false, target); }

        boolean isExit() { return isExit; }
        boolean isReturn() { return isReturn; }
        boolean isEventHandled() { return isEventHandled; }
        boolean isGoto() { return gotoTarget != null; }
        String getGotoTarget() { return gotoTarget; }
    }
}
