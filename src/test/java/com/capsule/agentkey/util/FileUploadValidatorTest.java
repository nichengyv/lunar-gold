package com.capsule.agentkey.util;

import com.capsule.agentkey.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FileUploadValidator 纯单元测试：附件扩展名白名单（纯文本 + 图片）。
 * 文档知识库板块已剥离，PDF/Word/Excel 等文档类型不再支持。
 */
class FileUploadValidatorTest {

    @Test
    void validateAttachment_plainTextTxt_accepted() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "note.txt", "text/plain",
                "hello world".getBytes(StandardCharsets.UTF_8));
        assertEquals("txt", FileUploadValidator.validateAttachment(file));
    }

    @Test
    void validateAttachment_markdown_accepted() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "readme.md", "text/markdown",
                "# title\nsome content".getBytes(StandardCharsets.UTF_8));
        assertEquals("md", FileUploadValidator.validateAttachment(file));
    }

    @Test
    void validateAttachment_exeExtension_rejected() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "evil.exe", "application/octet-stream",
                "MZ".getBytes(StandardCharsets.UTF_8));
        BusinessException e = assertThrows(BusinessException.class,
                () -> FileUploadValidator.validateAttachment(file));
        assertTrue(e.getMessage().contains("不支持的文件类型"));
    }

    @Test
    void validateAttachment_documentTypesRejected() {
        MockMultipartFile pdf = new MockMultipartFile(
                "file", "doc.pdf", "application/pdf", "%PDF-1.4".getBytes(StandardCharsets.UTF_8));
        MockMultipartFile docx = new MockMultipartFile(
                "file", "doc.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                new byte[]{0x50, 0x4B});
        BusinessException pdfError = assertThrows(BusinessException.class,
                () -> FileUploadValidator.validateAttachment(pdf));
        assertTrue(pdfError.getMessage().contains("不支持的文件类型"));
        assertThrows(BusinessException.class, () -> FileUploadValidator.validateAttachment(docx));
    }

    @Test
    void validateAttachment_emptyFile_rejected() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "empty.txt", "text/plain", new byte[0]);
        assertThrows(BusinessException.class, () -> FileUploadValidator.validateAttachment(file));
    }

    @Test
    void validateAttachment_noExtension_rejected() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "noext", "text/plain",
                "content".getBytes(StandardCharsets.UTF_8));
        assertThrows(BusinessException.class, () -> FileUploadValidator.validateAttachment(file));
    }

    @Test
    void validateAttachment_imageJpeg_accepted() {
        byte[] jpegBytes = new byte[]{
                (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
                0x00, 0x10, 'J', 'F', 'I', 'F', 0x00, 0x01, 0x01, 0x00,
                0x00, 0x01, 0x00, 0x01, 0x00, 0x00
        };
        MockMultipartFile file = new MockMultipartFile(
                "file", "photo.jpg", "image/jpeg", jpegBytes);
        assertEquals("jpg", FileUploadValidator.validateAttachment(file));
    }
}
