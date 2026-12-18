package net.pilgrim.vxml.storage;

import io.micronaut.core.annotation.Nullable;
import io.micronaut.core.io.ResourceResolver;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.vxml.config.VxmlConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Objects;
import java.util.Optional;

/**
 * Protocol handler for classpath-bundled audio assets ({@code classpath:<path>})
 * restricted to allowed prefixes and bounded by {@link VxmlConfiguration#getMaxDocumentSizeBytes()}.
 */
@Singleton
public class ClasspathProtocolHandler implements MediaProtocolHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ClasspathProtocolHandler.class);
    private final ResourceResolver resourceResolver = new ResourceResolver();
    private final VxmlConfiguration config;

    public ClasspathProtocolHandler() {
        this(new VxmlConfiguration());
    }

    @Inject
    public ClasspathProtocolHandler(@Nullable VxmlConfiguration config) {
        this.config = config != null ? config : new VxmlConfiguration();
    }

    @Override
    public String getScheme() {
        return "classpath";
    }

    @Override
    public byte[] read(URI uri) throws IOException {
        Objects.requireNonNull(uri, "uri must not be null");
        String uriStr = uri.toString();
        String rawPath = uriStr.substring("classpath:".length());
        String path = NetworkAddressGuard.validateClasspathPath(rawPath, NetworkAddressGuard.DEFAULT_CLASSPATH_PREFIXES);

        Optional<InputStream> streamOpt = resourceResolver.getResourceAsStream("classpath:" + path);
        if (streamOpt.isPresent()) {
            try (InputStream is = streamOpt.get()) {
                return NetworkAddressGuard.readBounded(is, Math.max(1, config.getMaxDocumentSizeBytes()));
            }
        }
        return new byte[0];
    }
}
