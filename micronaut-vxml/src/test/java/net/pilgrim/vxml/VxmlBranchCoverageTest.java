package net.pilgrim.vxml;

import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.config.VxmlConfiguration;
import net.pilgrim.vxml.grammar.GrammarMatchResult;
import net.pilgrim.vxml.grammar.srgs.SrgsGrammar;
import net.pilgrim.vxml.grammar.srgs.SrgsMatcher;
import net.pilgrim.vxml.grammar.srgs.SrgsXmlParser;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.storage.ProvStorageConfiguration;
import net.pilgrim.vxml.storage.ProvStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class VxmlBranchCoverageTest {

    @Test
    public void testSrgsXmlParserAndMatcher() throws Exception {
        String xml = "<grammar mode=\"voice\" root=\"main\" version=\"1.0\" xml:lang=\"en-US\">\n" +
                "  <rule id=\"main\" scope=\"public\">\n" +
                "    <one-of>\n" +
                "      <item>yes <tag>out.choice='yes';</tag></item>\n" +
                "      <item>no <tag>out.choice='no';</tag></item>\n" +
                "      <item><ruleref uri=\"#sub\"/><tag>out.sub=rules.latest();</tag></item>\n" +
                "    </one-of>\n" +
                "  </rule>\n" +
                "  <rule id=\"sub\" scope=\"public\">\n" +
                "    <item>hello world</item>\n" +
                "  </rule>\n" +
                "</grammar>";

        SrgsXmlParser parser = new SrgsXmlParser();
        SrgsGrammar grammar = parser.parse(xml);
        assertNotNull(grammar);

        SrgsMatcher matcher = new SrgsMatcher();

        // Voice match with item tag
        GrammarMatchResult res1 = matcher.match(grammar, "YES", true);
        assertTrue(res1.isMatch());

        // Voice match with ruleref sequence (case-insensitive & whitespace)
        GrammarMatchResult res2 = matcher.match(grammar, "  hello   world  ", true);
        assertTrue(res2.isMatch());

        // No match voice
        GrammarMatchResult res3 = matcher.match(grammar, "unknown", true);
        assertFalse(res3.isMatch());
        assertFalse(res3.isIncomplete());

        // DTMF mode: exact match vs incomplete vs no-match
        String dtmfXml = "<grammar mode=\"dtmf\" root=\"digits\" version=\"1.0\">\n" +
                "  <rule id=\"digits\" scope=\"public\">\n" +
                "    <item>1234</item>\n" +
                "  </rule>\n" +
                "</grammar>";
        SrgsGrammar dtmfGrammar = parser.parse(dtmfXml);

        GrammarMatchResult dtmfExact = matcher.match(dtmfGrammar, "1234", false);
        assertTrue(dtmfExact.isMatch());

        GrammarMatchResult dtmfIncomplete = matcher.match(dtmfGrammar, "12", false);
        assertTrue(dtmfIncomplete.isIncomplete());

        GrammarMatchResult dtmfNoMatch = matcher.match(dtmfGrammar, "99", false);
        assertFalse(dtmfNoMatch.isMatch());
        assertFalse(dtmfNoMatch.isIncomplete());
    }

    @Test
    public void testVxmlDocumentLoaderCoverage(@TempDir Path tempDir) throws Exception {
        VxmlConfiguration config = new VxmlConfiguration();
        config.setDocumentDirectory(tempDir.toAbsolutePath().toString());
        config.setHttpEnabled(false);

        VxmlDocumentLoader loader = new VxmlDocumentLoader(config);

        // inline:
        VxmlDocument docInline = loader.loadDocument("inline:<vxml version=\"2.1\"><form id=\"f\"><block>hello</block></form></vxml>");
        assertNotNull(docInline);

        // classpath: found & FileNotFoundException
        Path cpTestFile = tempDir.resolve("welcome.vxml");
        Files.writeString(cpTestFile, "<vxml version=\"2.1\"><form id=\"f\"><block>hello</block></form></vxml>");
        // Instead of a real classpath file if not present, use inline or create file, but let's test classpath with a resource if available or catch FileNotFoundException.
        assertThrows(FileNotFoundException.class, () -> loader.loadDocument("classpath:/vxml/nonexistent.vxml"));

        // file: missing file -> FileNotFoundException
        assertThrows(FileNotFoundException.class, () -> loader.loadDocument("file://nonexistent.vxml"));

        // file: oversized file -> IllegalArgumentException
        config.setMaxDocumentSizeBytes(10);
        Path oversized = tempDir.resolve("oversized.vxml");
        Files.writeString(oversized, "<vxml version=\"2.1\">too large content</vxml>");
        assertThrows(IllegalArgumentException.class, () -> loader.loadDocument(oversized.toString()));
        config.setMaxDocumentSizeBytes(1024 * 1024);

        // file: path traversal / escape -> SecurityException
        assertThrows(SecurityException.class, () -> loader.loadDocument("../outside.vxml"));

        // http: disabled -> SecurityException, disallowed host, loopback
        assertThrows(SecurityException.class, () -> loader.loadDocument("http://example.com/doc.vxml"));

        // resolveUri branches
        assertEquals("http://example.com/doc.vxml", loader.resolveUri("http://example.com/base.vxml", "http://example.com/doc.vxml"));
        assertEquals("http://example.com/base.vxml#frag", loader.resolveUri("http://example.com/base.vxml", "#frag"));
        assertEquals("http://example.com/dir/relative.vxml", loader.resolveUri("http://example.com/dir/base.vxml", "relative.vxml"));
        assertEquals("target.vxml", loader.resolveUri(null, "target.vxml"));
    }

    @Test
    public void testProvStorageServiceCoverage(@TempDir Path tempDir) {
        ProvStorageConfiguration storageConfig = new ProvStorageConfiguration();
        storageConfig.setSafeRootPath(tempDir.toAbsolutePath().toString());
        storageConfig.setAllowFileProtocol(false);

        ProvStorageService service = new ProvStorageService(null, storageConfig);

        // isFileAllowed when allowFileProtocol = false
        assertFalse(service.isFileAllowed("file://" + tempDir.resolve("test.wav")));
        assertFalse(service.isFileAllowed(null));

        // allowFileProtocol = true
        storageConfig.setAllowFileProtocol(true);
        Path inside = tempDir.resolve("audio.wav");
        assertTrue(service.isFileAllowed("file://" + inside.toAbsolutePath()));

        Path outside = tempDir.getParent().resolve("outside.wav");
        assertFalse(service.isFileAllowed("file://" + outside.toAbsolutePath()));
    }
}
