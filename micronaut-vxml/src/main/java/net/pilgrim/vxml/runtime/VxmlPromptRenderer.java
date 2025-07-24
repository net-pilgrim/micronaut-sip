package net.pilgrim.vxml.runtime;

import net.pilgrim.vxml.ast.*;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.speech.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Non-blocking reactive renderer for VoiceXML 2.0/2.1/3.0 prompts, SSML, {@code <mark>},
 * {@code <audio>}, {@code <media>}, {@code <seq>}, {@code <par>}, and {@code <foreach>}.
 * <p>
 * Eliminates all {@code .block()} calls on {@link TtsClient} and {@link VxmlAudioLoader}
 * by composing synthesis and audio fetches reactively as {@link Mono}.
 */
final class VxmlPromptRenderer {

    private static final Logger LOG = LoggerFactory.getLogger(VxmlPromptRenderer.class);
    private static final Duration TTS_TIMEOUT = Duration.ofSeconds(10);

    record PromptMark(String name, long offsetMs) {}

    record RenderedPrompt(byte[] audio, List<PromptMark> marks) {
        static final RenderedPrompt EMPTY = new RenderedPrompt(new byte[0], List.of());
    }

    private static final class RenderAccumulator {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final List<PromptMark> marks = new ArrayList<>();
        final StringBuilder textBuffer = new StringBuilder();
    }

    private final String callId;
    private final VxmlScopeManager scopes;
    private final VxmlAudioLoader audioLoader;
    private final TtsClient ttsClient;
    private final Supplier<VxmlMedia> mediaSupplier;

    VxmlPromptRenderer(String callId,
                       VxmlScopeManager scopes,
                       VxmlAudioLoader audioLoader,
                       TtsClient ttsClient,
                       Supplier<VxmlMedia> mediaSupplier) {
        this.callId = callId;
        this.scopes = scopes;
        this.audioLoader = audioLoader;
        this.ttsClient = ttsClient;
        this.mediaSupplier = mediaSupplier;
    }

    Mono<RenderedPrompt> renderPrompts(List<VxmlPrompt> prompts) {
        if (prompts == null || prompts.isEmpty()) {
            return Mono.just(RenderedPrompt.EMPTY);
        }
        return Mono.defer(() -> {
            RenderAccumulator acc = new RenderAccumulator();
            Mono<Void> chain = Mono.empty();
            for (VxmlPrompt prompt : prompts) {
                chain = chain.then(Mono.defer(() -> {
                    if (!scopes.evalCondition(prompt.getCond())) {
                        return Mono.empty();
                    }
                    acc.textBuffer.setLength(0);
                    return renderContentList(prompt.getContents(), acc)
                            .then(flushTextBuffer(acc));
                }));
            }
            return chain.then(Mono.fromSupplier(() -> new RenderedPrompt(acc.out.toByteArray(), acc.marks)));
        });
    }

    Mono<RenderedPrompt> renderSingleContent(VxmlPromptContent content) {
        if (content == null) {
            return Mono.just(RenderedPrompt.EMPTY);
        }
        return Mono.defer(() -> {
            RenderAccumulator acc = new RenderAccumulator();
            return renderContentList(List.of(content), acc)
                    .then(flushTextBuffer(acc))
                    .then(Mono.fromSupplier(() -> new RenderedPrompt(acc.out.toByteArray(), acc.marks)));
        });
    }

    private Mono<Void> renderContentList(List<VxmlPromptContent> contents, RenderAccumulator acc) {
        if (contents == null || contents.isEmpty()) {
            return Mono.empty();
        }
        Mono<Void> chain = Mono.empty();
        for (VxmlPromptContent content : contents) {
            chain = chain.then(Mono.defer(() -> renderContentItem(content, acc)));
        }
        return chain;
    }

    private Mono<Void> renderContentItem(VxmlPromptContent content, RenderAccumulator acc) {
        return switch (content) {
            case VxmlTextContent text -> {
                acc.textBuffer.append(text.getText());
                yield Mono.empty();
            }
            case VxmlValue value -> {
                Object evaluated = scopes.eval(value.getExpr());
                if (evaluated != null) {
                    acc.textBuffer.append(evaluated);
                }
                yield Mono.empty();
            }
            case VxmlMark mark -> flushTextBuffer(acc).then(Mono.fromRunnable(() -> {
                String markName = scopes.resolveSrcOrExpr(mark.getName(), mark.getNameExpr());
                if (markName != null && !markName.isBlank()) {
                    long offsetMs = acc.out.size() / VxmlAudioProcessor.BYTES_PER_MS;
                    acc.marks.add(new PromptMark(markName, offsetMs));
                }
            }));
            case VxmlForEach forEach -> {
                List<Object> items = scopes.resolveIterable(scopes.eval(forEach.getArrayExpr()));
                Mono<Void> loop = Mono.empty();
                for (Object item : items) {
                    loop = loop.then(Mono.defer(() -> {
                        if (forEach.getItemName() != null && !forEach.getItemName().isBlank()) {
                            scopes.dialogScope().put(forEach.getItemName(), item != null ? item : "");
                        }
                        return renderContentList(forEach.getPromptContents(), acc);
                    }));
                }
                yield loop;
            }
            case VxmlAudio audio -> renderAudioElement(audio, acc);
            case VxmlMediaElement mediaEl -> renderMediaElement(mediaEl, acc);
            case VxmlSeq seq -> {
                if (!scopes.evalCondition(seq.getCond())) {
                    yield Mono.empty();
                }
                yield renderContentList(seq.getChildren(), acc);
            }
            case VxmlPar par -> renderParElement(par, acc);
            case VxmlSsml ssml -> renderSsmlElement(ssml, acc);
        };
    }

    private Mono<Void> renderAudioElement(VxmlAudio audio, RenderAccumulator acc) {
        return flushTextBuffer(acc).then(Mono.defer(() -> {
            String src = scopes.resolveSrcOrExpr(audio.getSrc(), audio.getExpr());
            if (src == null || src.isBlank()) {
                appendAlt(audio.getAlt(), acc);
                return Mono.empty();
            }
            if (isVideoUri(src, null)) {
                return handleVideoFile(src, null);
            }
            return loadAudioSafe(src, "prompt audio '" + src + "'")
                    .doOnNext(pcm -> {
                        if (pcm.length > 0) {
                            acc.out.writeBytes(pcm);
                        } else {
                            appendAlt(audio.getAlt(), acc);
                        }
                    })
                    .then();
        }));
    }

    private Mono<Void> renderMediaElement(VxmlMediaElement mediaEl, RenderAccumulator acc) {
        if (!scopes.evalCondition(mediaEl.getCond())) {
            return Mono.empty();
        }
        return flushTextBuffer(acc).then(Mono.defer(() -> {
            String src = scopes.resolveSrcOrExpr(mediaEl.getSrc(), mediaEl.getSrcExpr());
            if (src == null || src.isBlank()) {
                return renderFallback(mediaEl, acc);
            }
            if (isVideoUri(src, mediaEl.getType())) {
                return handleVideoFile(src, mediaEl.getType());
            }
            return loadAudioSafe(src, "VoiceXML 3.0 <media src='" + src + "'>")
                    .flatMap(pcm -> {
                        if (pcm.length > 0) {
                            pcm = VxmlAudioProcessor.applyClip(pcm, mediaEl.getClipBeginMs(), mediaEl.getClipEndMs());
                            pcm = VxmlAudioProcessor.applyGainDb(pcm, mediaEl.getSoundLevelDb());
                            pcm = VxmlAudioProcessor.applySpeed(pcm, mediaEl.getSpeed());
                            pcm = VxmlAudioProcessor.applyRepeat(pcm, mediaEl.getRepeatCount());
                            if (pcm.length > 0) {
                                acc.out.writeBytes(pcm);
                                return Mono.empty();
                            }
                        }
                        return renderFallback(mediaEl, acc);
                    });
        }));
    }

    private Mono<Void> renderFallback(VxmlMediaElement mediaEl, RenderAccumulator acc) {
        if (!mediaEl.getFallbackContents().isEmpty()) {
            return renderContentList(mediaEl.getFallbackContents(), acc);
        }
        return Mono.empty();
    }

    private Mono<Void> renderParElement(VxmlPar par, RenderAccumulator acc) {
        if (!scopes.evalCondition(par.getCond())) {
            return Mono.empty();
        }
        return flushTextBuffer(acc).then(Mono.defer(() -> {
            long baseOffsetMs = acc.out.size() / VxmlAudioProcessor.BYTES_PER_MS;
            List<byte[]> parallelTracks = new ArrayList<>();
            Mono<Void> chain = Mono.empty();
            for (VxmlPromptContent child : par.getChildren()) {
                chain = chain.then(Mono.defer(() -> renderSingleContent(child).doOnNext(track -> {
                    if (track.audio().length > 0) {
                        parallelTracks.add(track.audio());
                    }
                    for (PromptMark m : track.marks()) {
                        acc.marks.add(new PromptMark(m.name(), baseOffsetMs + m.offsetMs()));
                    }
                }).then()));
            }
            return chain.then(Mono.fromRunnable(() -> {
                byte[] mixed = VxmlAudioProcessor.mixPcmTracks(parallelTracks);
                if (mixed.length > 0) {
                    acc.out.writeBytes(mixed);
                }
            }));
        }));
    }

    private Mono<Void> renderSsmlElement(VxmlSsml ssml, RenderAccumulator acc) {
        return switch (ssml.getTagName()) {
            case "break" -> flushTextBuffer(acc).then(Mono.fromRunnable(() -> {
                long durationMs = VxmlAudioProcessor.parseBreakDurationMs(
                        ssml.getAttribute("time"), ssml.getAttribute("strength"));
                byte[] silence = VxmlAudioProcessor.generateSilenceMs(durationMs);
                if (silence.length > 0) {
                    acc.out.writeBytes(silence);
                }
            }));
            case "say-as" -> {
                String raw = collectPlainText(ssml.getChildren());
                acc.textBuffer.append(VxmlAudioProcessor.formatSayAs(raw, ssml.getAttribute("interpret-as")));
                yield Mono.empty();
            }
            case "sub" -> {
                String alias = ssml.getAttribute("alias");
                if (alias != null && !alias.isBlank()) {
                    acc.textBuffer.append(alias);
                    yield Mono.empty();
                }
                yield renderContentList(ssml.getChildren(), acc);
            }
            default -> renderContentList(ssml.getChildren(), acc);
        };
    }

    private String collectPlainText(List<VxmlPromptContent> contents) {
        StringBuilder sb = new StringBuilder();
        for (VxmlPromptContent c : contents) {
            if (c instanceof VxmlTextContent t) {
                sb.append(t.getText());
            } else if (c instanceof VxmlValue v) {
                Object val = scopes.eval(v.getExpr());
                if (val != null) sb.append(val);
            } else if (c instanceof VxmlSsml s) {
                sb.append(collectPlainText(s.getChildren()));
            }
        }
        return sb.toString();
    }

    private Mono<Void> flushTextBuffer(RenderAccumulator acc) {
        return Mono.defer(() -> {
            if (acc.textBuffer.length() == 0 || ttsClient == null) {
                return Mono.empty();
            }
            String text = acc.textBuffer.toString();
            acc.textBuffer.setLength(0);
            Mono<byte[]> synthesized = ttsClient.synthesize(text, null, null);
            if (synthesized == null) {
                return Mono.empty();
            }
            return synthesized
                    .timeout(TTS_TIMEOUT)
                    .onErrorResume(e -> {
                        LOG.warn("TTS synthesis failed for Call-ID {}: {}", callId, e.getMessage());
                        return Mono.empty();
                    })
                    .doOnNext(pcm -> {
                        if (pcm != null && pcm.length > 0) {
                            acc.out.writeBytes(pcm);
                        }
                    })
                    .then();
        });
    }

    private Mono<byte[]> loadAudioSafe(String src, String label) {
        return audioLoader.loadAudioAsync(src)
                .defaultIfEmpty(new byte[0])
                .onErrorResume(e -> {
                    LOG.warn("Failed loading {} for Call-ID: {}", label, callId);
                    return Mono.just(new byte[0]);
                });
    }

    private Mono<Void> handleVideoFile(String src, String explicitType) {
        return audioLoader.loadAudioAsync(src)
                .defaultIfEmpty(new byte[0])
                .doOnNext(videoData -> {
                    VxmlMedia media = mediaSupplier.get();
                    if (videoData != null && videoData.length > 0 && media != null) {
                        String mimeType = explicitType != null && !explicitType.isBlank() ? explicitType : "video/3gpp";
                        if (explicitType == null) {
                            if (src.endsWith(".webm")) {
                                mimeType = "video/webm";
                            } else if (src.endsWith(".mp4")) {
                                mimeType = "video/mp4";
                            }
                        }
                        media.showVideo(videoData, mimeType);
                    }
                })
                .onErrorResume(e -> {
                    LOG.warn("Failed loading video '{}' for Call-ID: {}", src, callId, e);
                    return Mono.empty();
                })
                .then();
    }

    private static void appendAlt(String alt, RenderAccumulator acc) {
        if (alt != null && !alt.isBlank()) {
            acc.textBuffer.append(alt);
        }
    }

    private static boolean isVideoUri(String src, String explicitType) {
        if (explicitType != null && explicitType.toLowerCase().startsWith("video/")) {
            return true;
        }
        String lower = src.toLowerCase();
        return lower.endsWith(".3gp") || lower.endsWith(".mp4") || lower.endsWith(".webm");
    }

    static boolean isBargeInAllowed(List<VxmlPrompt> prompts) {
        if (prompts == null || prompts.isEmpty()) return true;
        for (VxmlPrompt p : prompts) {
            if (!p.isBargeIn()) return false;
        }
        return true;
    }

    long getPromptTimeout(List<VxmlPrompt> prompts, VxmlField activeField) {
        if (prompts == null || prompts.isEmpty()) {
            String propTimeout = scopes.getProperty("timeout", activeField);
            return propTimeout != null ? VxmlRecord.parseDuration(propTimeout, 5000L) : 5000L;
        }
        return prompts.get(prompts.size() - 1).getTimeoutMs();
    }
}
