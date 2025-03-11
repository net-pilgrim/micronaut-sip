package net.pilgrim.sip.sdp;

import java.util.ArrayList;
import java.util.List;

/**
 * RFC 4566 SDP parser supporting session-level and media-level fields, per-media connection lines,
 * {@code port/num-of-ports}, and attributes.
 */
public final class SdpParser {

    public SdpMessage parse(String sdpText) {
        if (sdpText == null || sdpText.isBlank()) {
            throw new IllegalArgumentException("SDP text must not be empty");
        }

        SdpMessage message = new SdpMessage();
        SdpMessage.MediaDescription currentMedia = null;
        boolean hasVersion = false;
        int validLines = 0;

        String[] lines = sdpText.split("\\r?\\n");
        for (String raw : lines) {
            if (raw == null) {
                continue;
            }
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.length() < 2 || line.charAt(1) != '=' || !Character.isLetter(line.charAt(0))) {
                throw new IllegalArgumentException("Malformed SDP line: " + line);
            }

            char type = line.charAt(0);
            String value = line.substring(2).trim();
            validLines++;
            switch (type) {
                case 'v' -> {
                    hasVersion = true;
                    message.setVersion(value);
                }
                case 'o' -> message.setOrigin(value);
                case 's' -> message.setSessionName(value);
                case 'c' -> {
                    if (currentMedia != null) {
                        currentMedia.setConnection(value);
                    } else {
                        message.setConnection(value);
                    }
                }
                case 't' -> message.setTiming(value);
                case 'm' -> {
                    currentMedia = parseMediaLine(value);
                    message.addMediaDescription(currentMedia);
                }
                case 'a' -> {
                    if (currentMedia != null) {
                        currentMedia.addAttribute(value);
                    } else {
                        message.addSessionAttribute(value);
                    }
                }
                default -> {
                    // Valid RFC 4566 field type ignored by minimal model (e.g. b=, i=, u=, e=, p=, k=, r=, z=)
                }
            }
        }

        if (!hasVersion || validLines == 0) {
            throw new IllegalArgumentException("Invalid SDP: missing required v= version line");
        }

        return message;
    }

    private SdpMessage.MediaDescription parseMediaLine(String value) {
        String[] parts = value.split("\\s+");
        if (parts.length < 3) {
            throw new IllegalArgumentException("Invalid SDP media line: " + value);
        }
        String media = parts[0].trim();
        String portSpec = parts[1].trim();
        int port;
        int portCount = 1;
        try {
            int slash = portSpec.indexOf('/');
            if (slash >= 0) {
                port = Integer.parseInt(portSpec.substring(0, slash));
                portCount = Integer.parseInt(portSpec.substring(slash + 1));
            } else {
                port = Integer.parseInt(portSpec);
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid SDP media port: " + value, e);
        }
        if (port < 0 || port > 65535 || portCount < 1) {
            throw new IllegalArgumentException("SDP media port out of range: " + value);
        }
        String protocol = parts[2].trim();
        List<String> formats = new ArrayList<>();
        for (int i = 3; i < parts.length; i++) {
            String fmt = parts[i].trim();
            if (!fmt.isEmpty()) {
                formats.add(fmt);
            }
        }
        return new SdpMessage.MediaDescription(media, port, portCount, protocol, formats);
    }
}
