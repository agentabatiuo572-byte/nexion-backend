package ffdd.opsconsole.content.application;

import ffdd.opsconsole.shared.exception.BizException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Converts the primary HEIF image into the JPEG format used by existing chat clients. */
final class SupportHeifPhoto {
    private static final Logger log = LoggerFactory.getLogger(SupportHeifPhoto.class);
    private static final Set<String> HEIF_STILL_BRANDS = Set.of("mif1", "heic", "heix", "heim", "heis");
    private static final String CONVERT = """
            import sys
            from pillow_heif import open_heif

            source, target, max_pixels = sys.argv[1:]
            try:
                photo = open_heif(source)
                width, height = photo.size
                if width <= 0 or height <= 0 or width * height > int(max_pixels):
                    sys.exit(2)
                # libheif applies the container orientation when decoding.
                image = photo.to_pillow()
                if image.mode != "RGB":
                    image = image.convert("RGB")
            except (EOFError, IndexError, OSError, RuntimeError, SyntaxError, ValueError):
                sys.exit(3)
            image.info.clear()
            image.save(target, format="JPEG", quality=85)
            """;

    private SupportHeifPhoto() {}

    static boolean hasHeifBrand(byte[] bytes) {
        if (bytes.length < 16) return false;
        var header = ByteBuffer.wrap(bytes);
        long end = Integer.toUnsignedLong(header.getInt());
        if (header.getInt() != 0x66747970) return false; // ftyp
        if (end == 1) {
            if (bytes.length < 24) return false;
            end = header.getLong();
        }
        int majorOffset = header.position();
        if (end < majorOffset + 8 || end > bytes.length || end % 4 != 0) return false;
        String major = new String(bytes, majorOffset, 4, StandardCharsets.US_ASCII);
        if (!HEIF_STILL_BRANDS.contains(major)) return false;
        for (int offset = majorOffset + 8; offset < end; offset += 4) {
            int brand = header.getInt(offset);
            if (brand == 0x61766966 || brand == 0x61766973) return false; // avif or avis
        }
        return true;
    }

    static SupportAttachmentService.Encoded decode(Path python, byte[] original, SupportAttachmentPolicy.View limits,
            String rawHash) {
        Path dir;
        try {
            dir = Files.createTempDirectory("support-heif-");
        } catch (IOException ex) {
            log.warn("Cannot create a private HEIF work directory", ex);
            throw unavailable();
        }
        Path input = dir.resolve("input.heif");
        Path output = dir.resolve("output.jpg");
        Process process = null;
        try {
            Files.write(input, original);
            var builder = new ProcessBuilder(python.toString(), "-I", "-B", "-c", CONVERT,
                    input.toString(), output.toString(), limits.maxPixels().toString());
            builder.environment().clear();
            process = builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                log.warn("Support HEIF conversion timed out");
                throw unavailable();
            }
            switch (process.exitValue()) {
                case 2 -> throw new BizException(413, "ATTACHMENT_PIXEL_LIMIT");
                case 3 -> throw new BizException(422, "ATTACHMENT_DECODE_FAILED");
                case 0 -> { }
                default -> {
                    log.warn("Support HEIF conversion exited with status {}", process.exitValue());
                    throw unavailable();
                }
            }
            byte[] jpeg;
            try (var stream = Files.newInputStream(output)) {
                jpeg = stream.readNBytes(Math.toIntExact(limits.maxBytes()) + 1);
            }
            if (jpeg.length > limits.maxBytes()) throw new BizException(413, "ATTACHMENT_TOO_LARGE");
            try (var imageInput = new MemoryCacheImageInputStream(new ByteArrayInputStream(jpeg))) {
                var reader = ImageIO.getImageReadersByFormatName("jpeg").next();
                try {
                    reader.setInput(imageInput, false, true);
                    return new SupportAttachmentService.Encoded("image/jpeg",
                            reader.getWidth(0), reader.getHeight(0), jpeg, rawHash);
                } finally {
                    reader.dispose();
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException ex) {
            log.warn("Support HEIF conversion failed", ex);
            throw unavailable();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            for (Path path : List.of(output, input, dir)) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ex) {
                    log.warn("Cannot clean support HEIF temporary file", ex);
                }
            }
        }
    }

    private static BizException unavailable() {
        return new BizException(503, "ATTACHMENT_DECODER_UNAVAILABLE");
    }
}
