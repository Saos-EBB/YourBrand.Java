package yb.mod.media;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Container-Erkennung an den ersten Bytes: richtige Art, falsche Art, HEIC. */
class MagicBytesTest {

    private static byte[] bytes(int... b) {
        byte[] out = new byte[b.length];
        for (int i = 0; i < b.length; i++) {
            out[i] = (byte) b[i];
        }
        return out;
    }

    private static byte[] ftyp(String brand) {
        byte[] out = new byte[32];
        byte[] f = ("\0\0\0\u0018ftyp" + brand).getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(f, 0, out, 0, f.length);
        return out;
    }

    private static byte[] riffWebp() {
        byte[] out = new byte[32];
        byte[] f = "RIFF\0\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(f, 0, out, 0, f.length);
        return out;
    }

    private static final byte[] JPEG = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10);
    private static final byte[] PNG = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0);
    private static final byte[] WEBM = bytes(0x1A, 0x45, 0xDF, 0xA3, 0x9F);
    private static final byte[] OGG = "OggS\0\2".getBytes(StandardCharsets.ISO_8859_1);

    @Test
    void photos() {
        assertEquals(Optional.of("image/jpeg"), MagicBytes.detect("photo", JPEG));
        assertEquals(Optional.of("image/png"), MagicBytes.detect("photo", PNG));
        assertEquals(Optional.of("image/webp"), MagicBytes.detect("photo", riffWebp()));
    }

    @Test
    void riffThatIsNotWebpIsRejected() {
        byte[] wav = new byte[32];
        System.arraycopy("RIFF\0\0\0\0WAVEfmt ".getBytes(StandardCharsets.ISO_8859_1), 0, wav, 0, 16);
        assertEquals(Optional.empty(), MagicBytes.detect("photo", wav));
    }

    @Test
    void heicAndHeifAreRejected() {
        for (String brand : new String[]{"heic", "heix", "hevc", "heim", "heis", "mif1", "msf1"}) {
            assertEquals(Optional.empty(), MagicBytes.detect("photo", ftyp(brand)), brand);
            assertEquals(Optional.empty(), MagicBytes.detect("video", ftyp(brand)), brand);
            assertEquals(Optional.empty(), MagicBytes.detect("audio", ftyp(brand)), brand);
        }
    }

    @Test
    void audio() {
        assertEquals(Optional.of("audio/mpeg"), MagicBytes.detect("audio", "ID3\4\0".getBytes(StandardCharsets.ISO_8859_1)));
        assertEquals(Optional.of("audio/mpeg"), MagicBytes.detect("audio", bytes(0xFF, 0xFB, 0x90, 0)));
        assertEquals(Optional.of("audio/mpeg"), MagicBytes.detect("audio", bytes(0xFF, 0xE3, 0x90, 0)));
        assertEquals(Optional.of("audio/ogg"), MagicBytes.detect("audio", OGG));
        assertEquals(Optional.of("audio/mp4"), MagicBytes.detect("audio", ftyp("M4A ")));
        assertEquals(Optional.of("audio/webm"), MagicBytes.detect("audio", WEBM));
        assertEquals(Optional.empty(), MagicBytes.detect("audio", bytes(0xFF, 0xD8, 0xFF)));
        assertEquals(Optional.empty(), MagicBytes.detect("audio", ftyp("isom")));
    }

    @Test
    void video() {
        for (String brand : new String[]{"isom", "iso2", "mp41", "mp42", "avc1", "M4V "}) {
            assertEquals(Optional.of("video/mp4"), MagicBytes.detect("video", ftyp(brand)), brand);
        }
        assertEquals(Optional.of("video/quicktime"), MagicBytes.detect("video", ftyp("qt  ")));
        assertEquals(Optional.of("video/webm"), MagicBytes.detect("video", WEBM));
        assertEquals(Optional.empty(), MagicBytes.detect("video", ftyp("M4A ")));
        assertEquals(Optional.empty(), MagicBytes.detect("video", OGG));
    }

    @Test
    void kindAndContainerMustMatch() {
        assertEquals(Optional.empty(), MagicBytes.detect("audio", PNG));
        assertEquals(Optional.empty(), MagicBytes.detect("video", JPEG));
        assertEquals(Optional.empty(), MagicBytes.detect("photo", WEBM));
        assertEquals(Optional.empty(), MagicBytes.detect("photo", OGG));
        assertEquals(Optional.empty(), MagicBytes.detect("other", JPEG));
    }

    @Test
    void shortOrEmptyInputIsRejected() {
        for (String kind : new String[]{"photo", "audio", "video"}) {
            assertEquals(Optional.empty(), MagicBytes.detect(kind, new byte[0]), kind);
            assertEquals(Optional.empty(), MagicBytes.detect(kind, bytes(0xFF)), kind);
            assertEquals(Optional.empty(), MagicBytes.detect(kind, bytes(0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i')), kind);
        }
    }

    @Test
    void rangeParsing() {
        assertEquals(null, MediaServing.parseRange(null, 100));
        assertEquals(null, MediaServing.parseRange("items=0-1", 100));
        assertEquals(null, MediaServing.parseRange("bytes=0-1,5-6", 100));
        assertEquals(null, MediaServing.parseRange("bytes=5-2", 100));
        assertEquals(null, MediaServing.parseRange("bytes=abc", 100));
        assertEquals("10-19", join(MediaServing.parseRange("bytes=10-19", 100)));
        assertEquals("10-99", join(MediaServing.parseRange("bytes=10-", 100)));
        assertEquals("90-99", join(MediaServing.parseRange("bytes=-10", 100)));
        assertEquals("0-99", join(MediaServing.parseRange("bytes=-500", 100)));
        assertEquals("90-99", join(MediaServing.parseRange("bytes=90-5000", 100)));
        assertEquals(0, MediaServing.parseRange("bytes=100-", 100).length);
        assertEquals(0, MediaServing.parseRange("bytes=-0", 100).length);
        assertEquals(0, MediaServing.parseRange("bytes=99999999999999999999-", 100).length);
    }

    private static String join(long[] r) {
        return r[0] + "-" + r[1];
    }
}
