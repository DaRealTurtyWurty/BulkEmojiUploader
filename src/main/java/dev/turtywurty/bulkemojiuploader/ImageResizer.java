package dev.turtywurty.bulkemojiuploader;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

public class ImageResizer {
    public static void resizeImage(Path imagePath, Path outputPath, long maxSize) throws RuntimeException {
        try {
            BufferedImage originalImage = ImageIO.read(imagePath.toFile());
            int width = originalImage.getWidth();
            int height = originalImage.getHeight();
            double scale = 1.0;
            var baos = new ByteArrayOutputStream();

            do {
                int newWidth = (int) (width * scale);
                int newHeight = (int) (height * scale);
                Image tmp = originalImage.getScaledInstance(newWidth, newHeight, Image.SCALE_SMOOTH);
                var resized = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_ARGB);
                Graphics2D g2d = resized.createGraphics();
                g2d.drawImage(tmp, 0, 0, null);
                g2d.dispose();
                baos.reset();
                ImageIO.write(resized, "png", baos);
                scale -= 0.05;
            } while (baos.size() > maxSize && scale > 0.1);

            Files.write(outputPath, baos.toByteArray());
        } catch (Exception exception) {
            throw new RuntimeException("Failed to resize image: " + imagePath, exception);
        }
    }
}
