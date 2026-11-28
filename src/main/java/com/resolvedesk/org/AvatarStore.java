package com.resolvedesk.org;

import com.resolvedesk.config.SettingsService;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.regex.Pattern;

/**
 * Profile photos. An upload must really be a PNG or JPEG image (checked by its bytes and by decoding it, never by its
 * name or declared type), is cropped to a square and re-encoded as a 256-pixel JPEG. Re-encoding drops any metadata,
 * such as where a phone photo was taken, and anything hidden after the image data.
 */
@Component
public class AvatarStore {
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int SIZE = 256;
    private static final int MAX_SIDE = 6000;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final Path dir;

    public AvatarStore(SettingsService settings) throws IOException {
        dir = settings.dataDir().resolve("avatars");
        boolean fresh = !Files.exists(dir);
        Files.createDirectories(dir);
        if (fresh) {
            seed();
        }
    }

    /** A new data folder starts with the sample org's photos (Unsplash, free to use); after that, people manage their own. */
    private void seed() throws IOException {
        for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath:org/avatars/*.jpg")) {
            String name = r.getFilename();
            if (name != null && ID.matcher(name.substring(0, name.length() - 4)).matches()) {
                try (InputStream in = r.getInputStream()) {
                    Files.copy(in, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** Stores the photo and returns its version, which changes with every upload so browsers fetch the new one. */
    public String save(String personId, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Choose a photo first.");
        }
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("The photo is larger than 2 MB.");
        }
        boolean jpeg = bytes.length > 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8 && (bytes[2] & 0xff) == 0xff;
        boolean png = bytes.length > 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
        if (!jpeg && !png) {
            throw new IllegalArgumentException("A profile photo must be a PNG or JPEG image.");
        }
        BufferedImage source = decode(bytes);
        int side = Math.min(source.getWidth(), source.getHeight());
        BufferedImage out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setColor(Color.WHITE); // transparent PNGs get a white background
        g.fillRect(0, 0, SIZE, SIZE);
        int x = (source.getWidth() - side) / 2, y = (source.getHeight() - side) / 2;
        g.drawImage(source, 0, 0, SIZE, SIZE, x, y, x + side, y + side, null);
        g.dispose();
        Path f = file(personId);
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            Files.write(tmp, jpeg(out));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return version(personId);
    }

    /** Changes with each upload; null when there's no photo. */
    public String version(String personId) {
        Path f = file(personId);
        try {
            return Files.exists(f) ? Long.toString(Files.getLastModifiedTime(f).toMillis(), 36) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** The photo as JPEG, or null. */
    public byte[] read(String personId) {
        Path f = file(personId);
        try {
            return Files.exists(f) ? Files.readAllBytes(f) : null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void delete(String personId) {
        try {
            Files.deleteIfExists(file(personId));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Reads the size first, so a small file claiming enormous dimensions can't exhaust memory when decoded. */
    private static BufferedImage decode(byte[] bytes) {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("That file isn't an image this server can read.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                if (reader.getWidth(0) > MAX_SIDE || reader.getHeight(0) > MAX_SIDE) {
                    throw new IllegalArgumentException("The photo is too large; use one under " + MAX_SIDE + " pixels a side.");
                }
                if (reader.getWidth(0) < 32 || reader.getHeight(0) < 32) {
                    throw new IllegalArgumentException("The photo is too small; use one at least 32 pixels a side.");
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("That file isn't a readable image.");
        }
    }

    private static byte[] jpeg(BufferedImage image) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream out = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(out);
            ImageWriteParam p = writer.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(0.88f);
            writer.write(null, new IIOImage(image, null, null), p);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    private Path file(String personId) {
        if (personId == null || !ID.matcher(personId).matches()) {
            throw new IllegalArgumentException("Bad person id.");
        }
        return dir.resolve(personId + ".jpg");
    }
}
