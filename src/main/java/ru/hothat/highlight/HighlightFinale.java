package ru.hothat.highlight;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** One private, temporary Full HD photograph, never a candidate gameplay shot. */
final class HighlightFinale {
    static final int MS = 1600;
    static final String SEGMENT = "awards";
    private HighlightFinale() {}

    static byte[] jpeg(String data) {
        if (data == null || data.length() < 256 || data.length() > 1_000_000) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(data);
            if ((bytes[0]&255)!=255 || (bytes[1]&255)!=216 ||
                (bytes[bytes.length-2]&255)!=255 || (bytes[bytes.length-1]&255)!=217) return null;
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
                try {
                    reader.setInput(input, true, true);
                    if (reader.getWidth(0)!=1920 || reader.getHeight(0)!=1080) return null;
                    // Reject damaged files before handing the still to the editor.
                    reader.read(0).flush();
                    return bytes;
                } finally { reader.dispose(); }
            }
        } catch (IOException | RuntimeException invalid) { return null; }
    }
}
