package dev.desktop;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

final class ScreenImageEncoder {
    static byte[] encode(WindowsScreenCapture.Frame frame, String format, int quality, int limit) throws IOException {
        if (format.equals("bgrx")) return frame.pixels;
        BufferedImage image = new BufferedImage(frame.bounds.width(), frame.bounds.height(), BufferedImage.TYPE_INT_RGB);
        int[] rgb = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        for (int i = 0, index = 0; i < rgb.length; i++, index += 4)
            rgb[i] = (frame.pixels[index + 2] & 255) << 16
                    | (frame.pixels[index + 1] & 255) << 8 | (frame.pixels[index] & 255);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        OutputStream bounded = new OutputStream() {
            @Override public void write(int b) {
                check(1);
                encoded.write(b);
            }

            @Override public void write(byte[] data, int offset, int length) {
                check(length);
                encoded.write(data, offset, length);
            }

            private void check(int length) {
                if (length > limit - encoded.size())
                    throw ScreenCaptureSession.error("CAPTURE_TOO_LARGE", "The encoded image exceeds its byte limit.");
            }
        };
        ImageWriter writer = ImageIO.getImageWritersByFormatName(format).next();
        try (var stream = new MemoryCacheImageOutputStream(bounded)) {
            writer.setOutput(stream);
            ImageWriteParam options = writer.getDefaultWriteParam();
            if (format.equals("jpeg")) {
                options.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                options.setCompressionQuality(quality / 100f);
            }
            writer.write(null, new IIOImage(image, null, null), options);
        } finally {
            writer.dispose();
        }
        return encoded.toByteArray();
    }

    private ScreenImageEncoder() {}
}
