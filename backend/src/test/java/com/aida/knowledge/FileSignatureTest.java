package com.aida.knowledge;

import com.aida.knowledge.domain.FileSignature;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 魔数校验（M3.5 P2 的安全要求）。
 *
 * <p>扩展名是用户随手改的，文件头不是。这里锁住"改后缀骗不过去"这一条。</p>
 */
class FileSignatureTest {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
    private static final byte[] PDF = {'%', 'P', 'D', 'F', '-', '1', '.', '7'};
    private static final byte[] ZIP = {'P', 'K', 0x03, 0x04, 0x14, 0x00};
    private static final byte[] EXE = {'M', 'Z', (byte) 0x90, 0x00};

    @Test
    @DisplayName("扩展名与文件头一致时通过")
    void acceptsMatchingSignature() {
        assertThat(FileSignature.matches("png", PNG)).isTrue();
        assertThat(FileSignature.matches("jpg", JPEG)).isTrue();
        assertThat(FileSignature.matches("jpeg", JPEG)).isTrue();
        assertThat(FileSignature.matches("pdf", PDF)).isTrue();
        assertThat(FileSignature.matches("docx", ZIP)).isTrue();
        assertThat(FileSignature.matches("xlsx", ZIP)).isTrue();
    }

    @Test
    @DisplayName("改后缀骗不过去：exe 内容叫 .png 一律拒绝")
    void rejectsRenamedExecutable() {
        assertThat(FileSignature.matches("png", EXE)).isFalse();
        assertThat(FileSignature.matches("pdf", EXE)).isFalse();
        assertThat(FileSignature.matches("docx", EXE)).isFalse();
    }

    @Test
    @DisplayName("WEBP 的魔数在偏移 8 的位置，不能只看开头 RIFF")
    void recognisesWebp() {
        byte[] webp = {'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'W', 'E', 'B', 'P'};
        assertThat(FileSignature.matches("webp", webp)).isTrue();
        byte[] riffButNotWebp = {'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'A', 'V', 'I', ' '};
        assertThat(FileSignature.matches("webp", riffButNotWebp)).isFalse();
    }

    @Test
    @DisplayName("未知扩展名/空头部：返回 false（调用方已有白名单，走到这里是异常）")
    void rejectsUnknownOrEmpty() {
        assertThat(FileSignature.matches("zip", ZIP)).isFalse();
        assertThat(FileSignature.matches("png", new byte[0])).isFalse();
        assertThat(FileSignature.matches(null, PNG)).isFalse();
    }
}
