package net.pilgrim.vxml.loader;

import net.pilgrim.vxml.config.VxmlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VxmlDocumentLoaderSecurityTest {

    @Test
    void testFileLoadingDisabledByDefault() {
        VxmlConfiguration config = new VxmlConfiguration();
        VxmlDocumentLoader loader = new VxmlDocumentLoader(config);
        assertThrows(SecurityException.class, () -> loader.loadDocument("file:///etc/passwd"));
    }

    @Test
    void testPathTraversalForbidden(@TempDir Path tempDir) {
        VxmlConfiguration config = new VxmlConfiguration();
        config.setDocumentDirectory(tempDir.toString());
        VxmlDocumentLoader loader = new VxmlDocumentLoader(config);

        assertThrows(SecurityException.class, () -> loader.loadDocument("file:///etc/passwd"));
        assertThrows(SecurityException.class, () -> loader.loadDocument("../outside.vxml"));
    }
}
