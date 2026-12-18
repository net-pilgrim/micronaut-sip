package net.pilgrim.sgw.asn1;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BerCodecTest {

    @Test
    void testEncodeAndDecodeInteger() {
        BerTlv tlv = BerCodec.integer(42);
        assertEquals(BerTag.INTEGER, tlv.getTag());
        assertEquals("02012a", tlv.toHex());
        assertEquals(42, tlv.asInteger());

        BerTlv decoded = BerCodec.decodeHex("02012a");
        assertEquals(BerTag.INTEGER, decoded.getTag());
        assertEquals(42, decoded.asInteger());
    }

    @Test
    void testEncodeAndDecodeOctetString() {
        BerTlv tlv = BerCodec.octetString(BerTag.OCTET_STRING, "Hello");
        assertEquals("040548656c6c6f", tlv.toHex());
        assertEquals("Hello", tlv.asString());

        BerTlv decoded = BerCodec.decodeHex("040548656c6c6f");
        assertEquals("Hello", decoded.asString());
    }

    @Test
    void testConstructedSequence() {
        BerTlv intTlv = BerCodec.contextInteger(0, 100);
        BerTlv strTlv = BerCodec.contextOctetString(2, "Test");

        BerTlv seq = BerCodec.sequence(intTlv, strTlv);
        assertTrue(seq.isConstructed());
        assertEquals(2, seq.getChildren().size());

        String hex = seq.toHex();
        assertNotNull(hex);

        BerTlv decoded = BerCodec.decodeHex(hex);
        assertTrue(decoded.isConstructed());
        assertEquals(2, decoded.getChildren().size());

        BerTlv child0 = decoded.findChild(0).orElseThrow();
        assertEquals(100, child0.asInteger());

        BerTlv child2 = decoded.findChild(2).orElseThrow();
        assertEquals("Test", child2.asString());
    }

    @Test
    void testLongFormLengthEncoding() {
        byte[] largeValue = new byte[250];
        for (int i = 0; i < largeValue.length; i++) {
            largeValue[i] = (byte) (i & 0xFF);
        }

        BerTlv tlv = BerCodec.octetString(largeValue);
        byte[] encoded = tlv.encode();

        // Tag (1 byte) + Length (0x81, 0xFA = 2 bytes) + Value (250 bytes) = 253 bytes
        assertEquals(253, encoded.length);
        assertEquals(0x04, encoded[0]);
        assertEquals((byte) 0x81, encoded[1]);
        assertEquals((byte) 250, encoded[2]);

        BerTlv decoded = BerCodec.decode(encoded);
        assertEquals(250, decoded.getLength());
        assertArrayEquals(largeValue, decoded.getValueBytes());
    }

    @Test
    void testToMapPresentation() {
        BerTlv seq = BerCodec.sequence(
                BerCodec.integer(1),
                BerCodec.octetString(BerTag.UTF8_STRING, "world")
        );
        Map<String, Object> map = seq.toMap();
        assertTrue((Boolean) map.get("constructed"));
        assertTrue(map.containsKey("children"));
        List<?> children = (List<?>) map.get("children");
        assertEquals(2, children.size());
    }

    @Test
    void testRejectsDeeplyNestedBer() {
        BerTlv current = BerCodec.integer(1);
        for (int i = 0; i <= BerCodec.MAX_DEPTH + 1; i++) {
            current = BerCodec.sequence(current);
        }
        byte[] encoded = current.encode();
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> BerCodec.decode(encoded));
        assertTrue(ex.getMessage().contains("depth"));
    }

    @Test
    void testRejectsOversizedAndOverflowingLengths() {
        // 5-byte length: tag 0x04, len-of-len 0x85, 5 length bytes
        byte[] fiveByteLen = new byte[]{0x04, (byte) 0x85, 0x00, 0x00, 0x00, 0x00, 0x01, 0x41};
        assertThrows(IllegalArgumentException.class, () -> BerCodec.decode(fiveByteLen));

        // 4-byte length with high bit set (0x80000001 -> negative signed int)
        byte[] overflowLen = new byte[]{0x04, (byte) 0x84, (byte) 0x80, 0x00, 0x00, 0x01, 0x41};
        assertThrows(IllegalArgumentException.class, () -> BerCodec.decode(overflowLen));
    }

    @Test
    void testRejectsOverflowingMultiOctetTag() {
        // Multi-octet tag with 6 continuation bytes (overflows 31-bit int)
        byte[] overflowTag = new byte[]{0x1F, (byte) 0x8F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x01, 0x01, 0x00};
        assertThrows(IllegalArgumentException.class, () -> BerTag.decode(overflowTag, 0));

        // Zero-padded 6-octet tag (DoS / > 5 octets)
        byte[] paddedTag = new byte[]{0x1F, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01};
        assertThrows(IllegalArgumentException.class, () -> BerTag.decode(paddedTag, 0));
    }

    @Test
    void testIndefiniteLengthConstructedBerDecodingAndValidation() {
        // Wireshark-style nested indefinite-length TCAP BEGIN:
        // 62 80  48 04 01020304  6c 80  a1 06 02 01 01 02 01 00  00 00  00 00
        String hex = "62804804010203046c80a10602010102010000000000";
        BerTlv decoded = BerCodec.decodeHex(hex);
        assertTrue(decoded.isConstructed());
        assertEquals(2, decoded.getTag().getTagNumber());
        assertEquals(2, decoded.getChildren().size());
        assertEquals("01020304", decoded.getChildren().get(0).getValueHex());
        assertEquals(1, decoded.getChildren().get(1).getChildren().size());

        // Indefinite length on primitive tag is invalid per X.690 §8.1.3.6
        assertThrows(IllegalArgumentException.class, () -> BerCodec.decodeHex("048001020000"));
        // Unterminated indefinite length (missing 00 00 EOC)
        assertThrows(IllegalArgumentException.class, () -> BerCodec.decodeHex("3080020101"));
    }
}
