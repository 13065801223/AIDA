package com.aida.model.domain;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.SecureRandom;

/**
 * 能力探测用的小图（M3.5）：红底白字，随机 3 个字符。
 *
 * <p>为什么用随机字符：固定字符串会被纯文本模型"猜中"（问"图里是什么字"回 AIDA），
 * 于是"不支持图片"的模型也会被判成支持。随机字符让"没看到图"必然答错。</p>
 *
 * <p>为什么用 JDK 自带的 BufferedImage：只为一张 128x64 的图引一个图像库不值得；
 * 这里也不需要字体文件——逻辑字体在 Windows/Linux 都有。</p>
 */
public final class VisionProbeImage {

    /** 只用形状差异大的字符，避免 1/l、0/O 这类容错读取。 */
    private static final char[] ALPHABET = {'A', 'D', 'I', 'V', '3', '5', '7'};
    private static final int WIDTH = 128;
    private static final int HEIGHT = 64;

    private VisionProbeImage() {
    }

    public record Probe(byte[] png, String expected) {
    }

    public static Probe random() {
        SecureRandom random = new SecureRandom();
        StringBuilder expected = new StringBuilder(3);
        for (int index = 0; index < 3; index++) {
            expected.append(ALPHABET[random.nextInt(ALPHABET.length)]);
        }
        return new Probe(render(expected.toString()), expected.toString());
    }

    private static byte[] render(String text) {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setColor(new Color(0xD0, 0x2B, 0x2B));
            graphics.fillRect(0, 0, WIDTH, HEIGHT);
            graphics.setColor(Color.WHITE);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 40));
            int textWidth = graphics.getFontMetrics().stringWidth(text);
            int x = Math.max(4, (WIDTH - textWidth) / 2);
            int y = (HEIGHT + graphics.getFontMetrics().getAscent()
                    - graphics.getFontMetrics().getDescent()) / 2;
            graphics.drawString(text, x, y);
        } finally {
            graphics.dispose();
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (IOException ex) {
            // 内存里画图不会真的 IO 失败；失败说明 JDK 缺 png 编码器，属于环境故障
            throw new IllegalStateException("生成探测图失败：" + ex.getMessage(), ex);
        }
    }
}
