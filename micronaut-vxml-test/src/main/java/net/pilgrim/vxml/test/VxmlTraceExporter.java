package net.pilgrim.vxml.test;

import net.pilgrim.vxml.runtime.VxmlTraceEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Exports a self-contained Playwright-style VoiceXML trace bundle:
 * <ul>
 *   <li>{@code call.wav} — 8 kHz 16-bit stereo WAV (Left = IVR, Right = Caller)</li>
 *   <li>{@code trace.json} — structured timeline of {@link VxmlTraceEvent}s and audio stats</li>
 *   <li>{@code trace.html} — standalone HTML viewer with embedded audio, waveform canvas, and clickable event log</li>
 * </ul>
 */
public final class VxmlTraceExporter {

    private VxmlTraceExporter() {}

    public static void export(Path outputDir,
                              String callId,
                              Instant startInstant,
                              List<VxmlTraceEvent> events,
                              VirtualVxmlMedia media) throws IOException {
        Files.createDirectories(outputDir);
        byte[] wavBytes = media.getStereoWavBytes();
        String json = toJson(callId, startInstant, events, media.computeIvrAudioStats());
        String html = toHtml(callId, wavBytes, json, media.getIvrAudioPcm(), media.getCallerAudioPcm());

        Files.write(outputDir.resolve("call.wav"), wavBytes);
        Files.writeString(outputDir.resolve("trace.json"), json, StandardCharsets.UTF_8);
        Files.writeString(outputDir.resolve("trace.html"), html, StandardCharsets.UTF_8);
    }

    public static String toJson(String callId,
                                Instant startInstant,
                                List<VxmlTraceEvent> events,
                                VirtualVxmlMedia.AudioStats stats) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"callId\": \"").append(escapeJson(callId)).append("\",\n");
        sb.append("  \"startInstant\": \"").append(startInstant).append("\",\n");
        sb.append("  \"audioStats\": {");
        sb.append("\"durationMs\": ").append(stats.durationMs()).append(", ");
        sb.append("\"activeAudioMs\": ").append(stats.activeAudioMs()).append(", ");
        sb.append("\"maxSilenceMs\": ").append(stats.maxSilenceMs()).append(", ");
        sb.append("\"peakAmplitude\": ").append(stats.peakAmplitude()).append(", ");
        sb.append("\"clippingSamples\": ").append(stats.clippingSamples()).append("},\n");
        sb.append("  \"events\": [\n");
        for (int i = 0; i < events.size(); i++) {
            VxmlTraceEvent e = events.get(i);
            long offsetMs = Math.max(0L, e.timestamp().toEpochMilli() - startInstant.toEpochMilli());
            sb.append("    {\"offsetMs\": ").append(offsetMs)
              .append(", \"type\": \"").append(e.type().name()).append("\"")
              .append(", \"attributes\": {");
            int aIdx = 0;
            for (Map.Entry<String, Object> entry : e.attributes().entrySet()) {
                if (aIdx++ > 0) sb.append(", ");
                sb.append("\"").append(escapeJson(entry.getKey())).append("\": ");
                Object val = entry.getValue();
                if (val instanceof Number || val instanceof Boolean) {
                    sb.append(val);
                } else {
                    sb.append("\"").append(escapeJson(String.valueOf(val))).append("\"");
                }
            }
            sb.append("}}").append(i + 1 < events.size() ? "," : "").append("\n");
        }
        sb.append("  ]\n}\n");
        return sb.toString();
    }

    public static String toHtml(String callId,
                                byte[] wavBytes,
                                String traceJson,
                                byte[] ivrPcm,
                                byte[] callerPcm) {
        String wavBase64 = Base64.getEncoder().encodeToString(wavBytes);
        String ivrPeaks = downsamplePeaksJson(ivrPcm, 400);
        String callerPeaks = downsamplePeaksJson(callerPcm, 400);

        return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8">
                  <title>VXML Trace — %s</title>
                  <style>
                    body { font-family: system-ui, sans-serif; margin: 20px; background: #0f172a; color: #e2e8f0; }
                    h1 { font-size: 1.2rem; margin-bottom: 12px; }
                    audio { width: 100%%; margin-bottom: 16px; }
                    canvas { width: 100%%; height: 140px; background: #1e293b; border-radius: 6px; display: block; margin-bottom: 16px; }
                    table { width: 100%%; border-collapse: collapse; font-size: 0.85rem; }
                    th, td { text-align: left; padding: 6px 10px; border-bottom: 1px solid #334155; }
                    tr:hover { background: #1e293b; cursor: pointer; }
                    .badge { padding: 2px 6px; border-radius: 4px; background: #334155; font-family: monospace; }
                  </style>
                </head>
                <body>
                  <h1>VXML Call Trace: %s</h1>
                  <audio id="player" controls src="data:audio/wav;base64,%s"></audio>
                  <canvas id="wave" width="1000" height="140"></canvas>
                  <table>
                    <thead><tr><th>Time (ms)</th><th>Event</th><th>Attributes</th></tr></thead>
                    <tbody id="rows"></tbody>
                  </table>
                  <script>
                    const trace = %s;
                    const ivrPeaks = %s;
                    const callerPeaks = %s;
                    const player = document.getElementById('player');
                    const rows = document.getElementById('rows');
                    trace.events.forEach(e => {
                      const tr = document.createElement('tr');
                      tr.innerHTML = `<td>${e.offsetMs}</td><td><span class="badge">${e.type}</span></td><td><code>${JSON.stringify(e.attributes)}</code></td>`;
                      tr.onclick = () => { player.currentTime = e.offsetMs / 1000; player.play(); };
                      rows.appendChild(tr);
                    });
                    const ctx = document.getElementById('wave').getContext('2d');
                    function drawTrack(peaks, yCenter, color) {
                      ctx.fillStyle = color;
                      const step = 1000 / Math.max(1, peaks.length);
                      peaks.forEach((p, i) => {
                        const h = Math.max(1, p * 28);
                        ctx.fillRect(i * step, yCenter - h, Math.max(1, step - 0.5), h * 2);
                      });
                    }
                    drawTrack(ivrPeaks, 38, '#38bdf8');
                    drawTrack(callerPeaks, 102, '#4ade80');
                  </script>
                </body>
                </html>
                """.formatted(escapeHtml(callId), escapeHtml(callId), wavBase64, traceJson, ivrPeaks, callerPeaks);
    }

    private static String downsamplePeaksJson(byte[] pcm, int buckets) {
        if (pcm == null || pcm.length < 2) {
            return "[]";
        }
        int totalSamples = pcm.length / 2;
        int count = Math.min(buckets, totalSamples);
        StringBuilder sb = new StringBuilder("[");
        for (int b = 0; b < count; b++) {
            int start = (int) ((long) b * totalSamples / count);
            int end = (int) ((long) (b + 1) * totalSamples / count);
            int peak = 0;
            for (int i = start; i < end; i++) {
                short s = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
                int abs = Math.abs(s == Short.MIN_VALUE ? Short.MAX_VALUE : s);
                if (abs > peak) peak = abs;
            }
            if (b > 0) sb.append(',');
            sb.append(String.format(java.util.Locale.ROOT, "%.3f", peak / 32767.0));
        }
        return sb.append(']').toString();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
