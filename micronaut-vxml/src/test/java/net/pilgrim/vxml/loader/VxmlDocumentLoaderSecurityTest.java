package net.pilgrim.vxml.loader;

import net.pilgrim.vxml.config.VxmlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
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

    @Test
    void testSymlinkEscapeForbidden(@TempDir Path tempDir) throws Exception {
        Path docRoot = Files.createDirectory(tempDir.resolve("docs"));
        Path outside = tempDir.resolve("secret.vxml");
        Files.writeString(outside, "<vxml version=\"2.1\"><form id=\"f\"><block>secret</block></form></vxml>");
        Files.createSymbolicLink(docRoot.resolve("escape.vxml"), outside);

        VxmlConfiguration config = new VxmlConfiguration();
        config.setDocumentDirectory(docRoot.toString());
        VxmlDocumentLoader loader = new VxmlDocumentLoader(config);

        assertThrows(SecurityException.class, () -> loader.loadDocument("escape.vxml"));
        assertThrows(SecurityException.class, () -> loader.loadDocument("file://" + docRoot.resolve("escape.vxml")));
    }
}
