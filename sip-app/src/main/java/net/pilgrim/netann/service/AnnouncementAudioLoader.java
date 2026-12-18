package net.pilgrim.netann.service;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.netann.config.NetannConfiguration;
import net.pilgrim.vxml.storage.NetworkAddressGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.pilgrim.vxml.loader.VxmlAudioLoader;

/**
 * Loads and decodes announcement audio prompts from various URL schemes
 * (classpath:, file:, http:, https:, /provisioned/, or builtin tones)
 * into standard 8000 Hz, 16-bit mono, signed PCM-16LE samples for RTP streaming.
 * Includes security controls against SSRF, memory exhaustion, and path traversal.
 */
@Singleton
public class AnnouncementAudioLoader implements VxmlAudioLoader {

    private static final Logger LOG = LoggerFactory.getLogger(AnnouncementAudioLoader.class);

    private static final AudioFormat TARGET_FORMAT = new AudioFormat(
            AudioFormat.Encoding.PCM_SIGNED,
            8000.0f, // 8 kHz
            16,      // 16-bit
            1,       // mono
            2,       // 2 bytes per frame
            8000.0f,
            false    // little-endian
    );

    private final NetannConfiguration config;
    private final Map<String, byte[]> provisionedPrompts = new ConcurrentHashMap<>();



    private interface AudioSource {
        byte[] load(String uri) throws FileNotFoundException, IOException;
    }

    private final Map<String, AudioSource> audioSources;

    public AnnouncementAudioLoader() {
        this(new NetannConfiguration());
    }

    @Inject
    public AnnouncementAudioLoader(@Nullable NetannConfiguration config) {
        this.config = config != null ? config : new NetannConfiguration();
        // Register default built-in tones
        provisionedPrompts.put("welcome", generateTone(440, 1000));
        provisionedPrompts.put("busy", generateTone(480, 500));

        this.audioSources = new ConcurrentHashMap<>();
        
        AudioSource toneSource = (uri) -> {
            String spec = uri.substring(uri.lastIndexOf(':') + 1);
            int freq = 440;
            int durMs = 1000;
            if (!spec.isBlank()) {
                String[] parts = spec.split("[,;]");
                try {
                    freq = Integer.parseInt(parts[0].trim());
                    if (parts.length > 1) {
                        durMs = Integer.parseInt(parts[1].trim());
                    }
                } catch (NumberFormatException ignored) {}
            }
            return generateTone(freq, durMs);
        };

        audioSources.put("builtin", toneSource);
        audioSources.put("tone", toneSource);
        audioSources.put("tts", toneSource);

        AudioSource provSource = (uri) -> {
            String id = uri.startsWith("/provisioned/") ? uri.substring(13) : uri.substring(12);
            id = id.trim().toLowerCase();
            byte[] cached = provisionedPrompts.get(id);
            if (cached != null) {
                return cached;
            }
            InputStream cpIn = getClass().getResourceAsStream("/prompts/" + id + ".wav");
            if (cpIn != null) {
                try (cpIn) {
                    return decodeWavOrPcm(readBoundedStream(cpIn, config.getMaxAudioSizeBytes()));
                }
            }
            throw new FileNotFoundException("Provisioned announcement not found: " + id);
        };
        audioSources.put("provisioned", provSource);

        AudioSource classpathSource = (uri) -> {
            String resourcePath = uri.startsWith("classpath:") ? uri.substring(10) :
                                  uri.startsWith("resource:") ? uri.substring(9) : uri;
            if (!resourcePath.startsWith("/")) {
                resourcePath = "/" + resourcePath;
            }
            InputStream in = getClass().getResourceAsStream(resourcePath);
            if (in == null) {
                throw new FileNotFoundException("Classpath announcement resource not found: " + resourcePath);
            }
            try (in) {
                return decodeWavOrPcm(readBoundedStream(in, config.getMaxAudioSizeBytes()));
            }
        };
        audioSources.put("classpath", classpathSource);
        audioSources.put("resource", classpathSource);

        AudioSource fileSource = (uri) -> {
            String pathStr = uri.startsWith("file://") ? uri.substring(7)
                    : uri.startsWith("file:") ? uri.substring(5) : uri;
            return loadFileAudio(pathStr);
        };
        audioSources.put("file", fileSource);

        AudioSource httpSource = (uri) -> loadHttpAudio(uri);
        audioSources.put("http", httpSource);
        audioSources.put("https", httpSource);
    }



    public NetannConfiguration getConfiguration() {
        return config;
    }

    public void registerProvisioned(String id, byte[] pcm16LeAudio) {
        if (id != null && pcm16LeAudio != null) {
            provisionedPrompts.put(id.trim().toLowerCase(), pcm16LeAudio);
        }
    }

    /**
     * Loads and decodes an announcement prompt into 8000 Hz 16-bit mono signed PCM-16LE audio.
     *
     * @param playUri URI specified in the RFC 4240 play= parameter
     * @return raw PCM-16LE audio bytes
     * @throws FileNotFoundException if the prompt cannot be found
     * @throws SecurityException     if the prompt URI violates SSRF, jail, or permission policies
     * @throws IOException           if retrieval, size cap, or audio decoding fails
     */
    public byte[] loadAudio(String playUri) throws FileNotFoundException, IOException {
        if (playUri == null || playUri.isBlank()) {
            throw new FileNotFoundException("Empty play URI");
        }

        String uri = playUri.trim();

        if (uri.startsWith("/provisioned/")) {
            return audioSources.get("provisioned").load(uri);
        }
        if (uri.startsWith("/prompts/") || uri.startsWith("prompts/")) {
            String p = uri.startsWith("/") ? uri : "/" + uri;
            return audioSources.get("classpath").load(p);
        }
        if (uri.startsWith("/") || (uri.length() > 2 && uri.charAt(1) == ':')) {
            return audioSources.get("file").load(uri);
        }

        int colonIdx = uri.indexOf(':');
        if (colonIdx > 0 && colonIdx < 15) {
            String scheme = uri.substring(0, colonIdx).toLowerCase();
            AudioSource src = audioSources.get(scheme);
            if (src != null) {
                return src.load(uri);
            }
        }

        byte[] cached = provisionedPrompts.get(uri.toLowerCase());
        if (cached != null) {
            return cached;
        }
        InputStream directIn = getClass().getResourceAsStream("/" + uri);
        if (directIn != null) {
            try (directIn) {
                return decodeWavOrPcm(readBoundedStream(directIn, config.getMaxAudioSizeBytes()));
            }
        }

        throw new FileNotFoundException("Announcement resource not found: " + uri);
    }

    private byte[] loadHttpAudio(String uriStr) throws FileNotFoundException, IOException {
        URI uri = URI.create(uriStr);
        validateHttpUrl(uri);

        URL url = uri.toURL();
        URLConnection rawConn = url.openConnection();
        if (!(rawConn instanceof HttpURLConnection httpConn)) {
            throw new SecurityException("Unsupported connection protocol for " + uriStr);
        }

        httpConn.setConnectTimeout(config.getHttpConnectTimeoutMs());
        httpConn.setReadTimeout(config.getHttpReadTimeoutMs());
        httpConn.setInstanceFollowRedirects(false);
        httpConn.setRequestProperty("User-Agent", "Micronaut-NetAnn/1.0");

        int status = httpConn.getResponseCode();
        if (status == HttpURLConnection.HTTP_NOT_FOUND) {
            throw new FileNotFoundException("Remote audio prompt not found: " + uriStr);
        }
        if (status < 200 || status >= 300) {
            throw new IOException("Remote audio server returned HTTP " + status + " for " + uriStr);
        }

        long contentLength = httpConn.getContentLengthLong();
        if (contentLength > config.getMaxAudioSizeBytes()) {
            throw new IOException("Remote audio prompt size (" + contentLength + " bytes) exceeds maximum configured limit ("
                    + config.getMaxAudioSizeBytes() + " bytes)");
        }

        try (InputStream in = httpConn.getInputStream()) {
            byte[] data = readBoundedStream(in, config.getMaxAudioSizeBytes());
            return decodeWavOrPcm(data);
        }
    }

    private void validateHttpUrl(URI uri) throws SecurityException {
        if (!config.isHttpEnabled()) {
            throw new SecurityException("HTTP audio prompt fetching is disabled by configuration");
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new SecurityException("Unsupported audio URI scheme: " + scheme);
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SecurityException("Missing host in HTTP audio URL: " + uri);
        }

        // Host allowlist check (if configured)
        if (!config.getAllowedHosts().isEmpty()) {
            boolean allowed = false;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            for (String allowedHost : config.getAllowedHosts()) {
                String lowerAllowed = allowedHost.trim().toLowerCase(Locale.ROOT);
                if (lowerHost.equals(lowerAllowed) || lowerHost.endsWith("." + lowerAllowed)) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) {
                throw new SecurityException("Host '" + host + "' is not permitted by allowed-hosts configuration");
            }
        }

        // SSRF protection: DNS resolution and private/loopback/metadata IP blocking
        if (config.isSsrfProtectionEnabled()) {
            NetworkAddressGuard.assertPublicHost(host);
        }
    }



    private byte[] loadFileAudio(String pathStr) throws FileNotFoundException, IOException {
        if (pathStr.indexOf('\0') >= 0 || pathStr.contains("..")) {
            throw new SecurityException("Path traversal ('..') is not permitted: " + pathStr);
        }

        // Fail closed unless promptDirectory is configured and exists on disk
        String jailDir = config.getPromptDirectory();
        if (jailDir == null || jailDir.isBlank()) {
            throw new SecurityException("Local file audio loading is disabled (promptDirectory not configured)");
        }
        Path jailPath = Path.of(jailDir);
        if (!Files.isDirectory(jailPath)) {
            throw new SecurityException("Configured prompt directory does not exist: " + jailDir);
        }
        Path realJail = jailPath.toRealPath();

        Path rawPath = Path.of(pathStr);
        Path candidate = (rawPath.isAbsolute() ? rawPath : realJail.resolve(rawPath)).normalize();
        if (!candidate.startsWith(realJail)) {
            throw new SecurityException("File path '" + pathStr + "' is outside allowed prompt directory '" + jailDir + "'");
        }

        if (!Files.exists(candidate)) {
            throw new FileNotFoundException("Announcement file not found: " + pathStr);
        }

        Path realTarget = candidate.toRealPath();
        if (!realTarget.startsWith(realJail)) {
            throw new SecurityException("File path '" + pathStr + "' escapes allowed prompt directory '" + jailDir + "'");
        }
        if (!Files.isRegularFile(realTarget)) {
            throw new FileNotFoundException("Announcement file not found: " + pathStr);
        }

        long size = Files.size(realTarget);
        if (size > config.getMaxAudioSizeBytes()) {
            throw new IOException("Audio file exceeds maximum allowed size (" + size + " > " + config.getMaxAudioSizeBytes() + " bytes)");
        }

        try (InputStream in = Files.newInputStream(realTarget)) {
            return decodeWavOrPcm(readBoundedStream(in, config.getMaxAudioSizeBytes()));
        }
    }

    private byte[] readBoundedStream(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Audio prompt size exceeds configured maximum limit of " + maxBytes + " bytes");
            }
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    /**
     * Decodes WAV data into 8000 Hz 16-bit mono signed PCM-16LE samples.
     * If the audio is not in WAV container format, treats it as raw PCM-16LE.
     */
    public byte[] decodeWavOrPcm(byte[] audioBytes) throws IOException {
        if (audioBytes == null || audioBytes.length == 0) {
            return new byte[0];
        }

        // Check for RIFF WAV header
        if (audioBytes.length >= 12
                && audioBytes[0] == 'R' && audioBytes[1] == 'I' && audioBytes[2] == 'F' && audioBytes[3] == 'F'
                && audioBytes[8] == 'W' && audioBytes[9] == 'A' && audioBytes[10] == 'V' && audioBytes[11] == 'E') {
            try (AudioInputStream sourceStream = AudioSystem.getAudioInputStream(new ByteArrayInputStream(audioBytes))) {
                AudioFormat sourceFormat = sourceStream.getFormat();
                if (isMatchingFormat(sourceFormat, TARGET_FORMAT)) {
                    return sourceStream.readAllBytes();
                }

                // Convert to 8kHz 16-bit mono PCM if possible
                try (AudioInputStream targetStream = AudioSystem.getAudioInputStream(TARGET_FORMAT, sourceStream)) {
                    return targetStream.readAllBytes();
                }
            } catch (Exception e) {
                LOG.warn("Failed decoding WAV with AudioSystem, attempting raw PCM extraction: {}", e.getMessage());
                // Fallback: Skip 44-byte standard WAV header if present
                if (audioBytes.length > 44) {
                    byte[] pcm = new byte[audioBytes.length - 44];
                    System.arraycopy(audioBytes, 44, pcm, 0, pcm.length);
                    return pcm;
                }
            }
        }

        return audioBytes;
    }

    private boolean isMatchingFormat(AudioFormat f1, AudioFormat f2) {
        return Math.abs(f1.getSampleRate() - f2.getSampleRate()) < 1.0f
                && f1.getSampleSizeInBits() == f2.getSampleSizeInBits()
                && f1.getChannels() == f2.getChannels()
                && f1.getEncoding() == f2.getEncoding()
                && f1.isBigEndian() == f2.isBigEndian();
    }

    public static final int MAX_TONE_DURATION_MS = 60_000;

    /**
     * Generates a 16-bit mono PCM-16LE sine wave at 8000 Hz.
     */
    public static byte[] generateTone(int frequencyHz, int durationMs) {
        long clampedMs = Math.max(0L, Math.min(MAX_TONE_DURATION_MS, durationMs));
        int clampedFreq = Math.max(0, Math.min(4000, frequencyHz));
        int sampleRate = 8000;
        int numSamples = (int) ((sampleRate * clampedMs) / 1000L);
        ByteBuffer buffer = ByteBuffer.allocate(numSamples * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < numSamples; i++) {
            double angle = 2.0 * Math.PI * i * clampedFreq / sampleRate;
            short sample = (short) (Math.sin(angle) * 16000);
            buffer.putShort(sample);
        }
        return buffer.array();
    }

    /**
     * Creates a valid WAV byte array containing an 8000 Hz 16-bit mono sine wave.
     */
    public static byte[] createWav(int frequencyHz, int durationMs) {
        byte[] pcm = generateTone(frequencyHz, durationMs);
        ByteBuffer wav = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        wav.putInt(36 + pcm.length);
        wav.put("WAVE".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        wav.put("fmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        wav.putInt(16);                 // subchunk1size (16 for PCM)
        wav.putShort((short) 1);         // audio format (1 = PCM)
        wav.putShort((short) 1);         // channels (1 = mono)
        wav.putInt(8000);                // sample rate
        wav.putInt(8000 * 2);            // byte rate
        wav.putShort((short) 2);         // block align
        wav.putShort((short) 16);        // bits per sample
        wav.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        wav.putInt(pcm.length);
        wav.put(pcm);
        return wav.array();
    }
}
