package com.resolvedesk.org;

import com.resolvedesk.config.SettingsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AvatarStoreTest {
    @TempDir Path temp;

    private static byte[] png(int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    @Test
    void aPhotoIsCroppedToASquareAndStoredAsASmallJpeg() throws Exception {
        AvatarStore store = new AvatarStore(new SettingsService(temp.toString()));
        assertThat(store.version("E9999")).isNull();
        String v = store.save("E9999", png(640, 400));
        assertThat(v).isNotNull().isEqualTo(store.version("E9999"));
        BufferedImage saved = ImageIO.read(new ByteArrayInputStream(store.read("E9999")));
        assertThat(saved.getWidth()).isEqualTo(256);
        assertThat(saved.getHeight()).isEqualTo(256);
        store.delete("E9999");
        assertThat(store.read("E9999")).isNull();
    }

    @Test
    void aNewDataFolderStartsWithTheSampleOrgPhotosButADeletedOneStaysDeleted() throws Exception {
        AvatarStore store = new AvatarStore(new SettingsService(temp.toString()));
        BufferedImage photo = ImageIO.read(new ByteArrayInputStream(store.read("E1100")));
        assertThat(photo.getWidth()).isEqualTo(256);
        assertThat(store.read("AI0001")).isNull();
        store.delete("E1100");
        assertThat(new AvatarStore(new SettingsService(temp.toString())).read("E1100")).isNull();
    }

    @Test
    void onlyRealPngAndJpegImagesAreAccepted() throws Exception {
        AvatarStore store = new AvatarStore(new SettingsService(temp.toString()));
        byte[] svg = "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> store.save("E2011", svg)).hasMessageContaining("PNG or JPEG");
        byte[] fake = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
        assertThatThrownBy(() -> store.save("E2011", fake)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.save("E2011", png(10, 10))).hasMessageContaining("too small");
        assertThatThrownBy(() -> store.save("../etc", png(64, 64))).hasMessageContaining("Bad person id");
    }
}
