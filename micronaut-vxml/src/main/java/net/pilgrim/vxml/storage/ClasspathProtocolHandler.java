package net.pilgrim.vxml.storage;

import io.micronaut.core.io.ResourceResolver;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Objects;
import java.util.Optional;

/**
 * Protocol handler for classpath-bundled audio assets ({@code classpath:<path>}).
 */
@Singleton
public class ClasspathProtocolHandler implements MediaProtocolHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ClasspathProtocolHandler.class);
    private final ResourceResolver resourceResolver = new ResourceResolver();

    @Override
    public String getScheme() {
        return "classpath";
    }

    @Override
    public byte[] read(URI uri) throws IOException {
        Objects.requireNonNull(uri, "uri must not be null");
        String uriStr = uri.toString();
        String path = uriStr.substring("classpath:".length());
        if (path.startsWith("/")) path = path.substring(1);

        Optional<InputStream> streamOpt = resourceResolver.getResourceAsStream("classpath:" + path);
        if (streamOpt.isPresent()) {
            try (InputStream is = streamOpt.get()) {
                return is.readAllBytes();
            } catch (Exception e) {
                LOG.warn("Failed reading classpath audio: {}", path, e);
            }
        }
        return new byte[0];
    }
}
