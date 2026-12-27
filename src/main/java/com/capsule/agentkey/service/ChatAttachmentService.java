package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.ChatAttachment;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.repository.ChatAttachmentRepository;
import com.capsule.agentkey.util.FileUploadValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
@Slf4j
public class ChatAttachmentService {

    private final ChatAttachmentRepository attachmentRepository;
    private final Path uploadDir;

    /** 单轮最多送给视觉模型的图片数，避免一次请求过大 */
    private static final int MAX_VISION_IMAGES = 4;
    /** 单张图片原始字节上限（DeepSeek 单图上限 32MiB，这里更保守，base64 会膨胀 4/3） */
    private static final long MAX_VISION_IMAGE_BYTES = 8L * 1024 * 1024;
    /** 一轮图片原始字节总量上限 */
    private static final long MAX_VISION_TOTAL_BYTES = 12L * 1024 * 1024;

    /** 视觉模型只支持 JPEG/PNG/GIF/WebP，bmp 要转换成 PNG 再发 */
    private static final Set<String> VISION_IMAGE_EXTS = Set.of("jpg", "jpeg", "png", "gif", "webp");
    private static final Set<String> IMAGE_EXTS = Set.of("jpg", "jpeg", "png", "gif", "bmp", "webp");

    private static final int ATTACHMENT_CONTEXT_MAX_CHARS = 15000;

    public ChatAttachmentService(ChatAttachmentRepository attachmentRepository) {
        this.attachmentRepository = attachmentRepository;
        this.uploadDir = Paths.get(System.getProperty("user.dir"), "uploads", "chat-attachments");
        ensureUploadDirExists();
    }

    private void ensureUploadDirExists() {
        try {
            if (!Files.exists(uploadDir)) {
                Files.createDirectories(uploadDir);
                log.info("创建聊天附件目录: {}", uploadDir.toAbsolutePath());
            }
        } catch (IOException e) {
            log.error("创建聊天附件目录失败: {}", uploadDir.toAbsolutePath(), e);
            throw new RuntimeException("上传目录初始化失败: " + e.getMessage(), e);
        }
    }

    public ChatAttachment uploadAttachment(Long userId, MultipartFile file, String description) throws IOException {
        //扩展名白名单校验；不通过直接抛 400，且附带可读错误消息
        String ext = FileUploadValidator.validateAttachment(file);
        String originalName = file.getOriginalFilename();

        ensureUploadDirExists();

        //生成服务器侧存储文件名（生成随机文件名）
        String fileName = UUID.randomUUID() + "." + ext;
        Path targetPath = uploadDir.resolve(fileName);
        //transferTo是真正的IO操作，把MultipartFile的二进制流写入服务器磁盘文件
        file.transferTo(targetPath);

        ChatAttachment attachment = new ChatAttachment();
        attachment.setUserId(userId);
        attachment.setFileName(originalName);
        attachment.setFileType(ext);
        attachment.setFileSize(file.getSize());
        attachment.setStoragePath(targetPath.toString());
        attachment.setDescription(description);
        String contentText = extractContent(targetPath, ext, originalName);
        attachment.setContentText(contentText);

        ChatAttachment saved = attachmentRepository.save(attachment);
        log.info("聊天附件上传成功 [userId={}, id={}, name={}, chars={}]",
                userId, saved.getId(), originalName, contentText.length());
        return saved;
    }

    public String buildFileContext(List<Long> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) return "";
        return buildFileContext(attachmentRepository.findAllById(attachmentIds), ATTACHMENT_CONTEXT_MAX_CHARS);
    }

    public String buildFileContext(List<ChatAttachment> attachments, int maxLenPerFile) {
        if (attachments.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("【用户上传了 ").append(attachments.size()).append(" 个文件，内容如下】\n");
        for (int i = 0; i < attachments.size(); i++) {
            ChatAttachment att = attachments.get(i);
            sb.append("--- 文件 ").append(i + 1).append(": ").append(att.getFileName())
                    .append(" (").append(formatFileSize(att.getFileSize())).append(") ---\n");
            if (att.getContentText() != null && !att.getContentText().isEmpty()) {
                String content = att.getContentText();
                if (content.length() > maxLenPerFile) {
                    content = content.substring(0, maxLenPerFile)
                            + "\n... [文件内容较长，已截断。如需分析后续内容，请告诉我继续阅读]";
                }
                sb.append(content).append("\n");
            }
            sb.append("\n");
        }
        sb.append("【文件内容结束，请基于以上文件内容回答用户问题】\n");
        return sb.toString();
    }

    public void linkAttachmentsToMessage(List<Long> attachmentIds, Long messageId) {
        if (attachmentIds == null || attachmentIds.isEmpty()) return;
        List<ChatAttachment> attachments = attachmentRepository.findAllById(attachmentIds);
        for (ChatAttachment att : attachments) {
            att.setMessageId(messageId);
        }
        attachmentRepository.saveAll(attachments);
    }

    public void deleteAttachment(Long id, Long userId) {
        ChatAttachment att = attachmentRepository.findById(id)
                .orElseThrow(() -> new BusinessException("附件不存在"));
        if (!att.getUserId().equals(userId)) {
            throw new BusinessException("无权操作");
        }
        try {
            Files.deleteIfExists(Paths.get(att.getStoragePath()));
        } catch (IOException e) {
            log.warn("删除附件文件失败: {}", att.getStoragePath());
        }
        attachmentRepository.delete(att);
    }

    /**
     * 把图片附件转成视觉模型可用的 base64 data URL。
     * 只处理 jpg/jpeg/png/gif/webp；bmp/svg 这类视觉模型不支持的格式直接跳过。
     */
    public List<ImageInput> buildImageInputs(Long userId, List<Long> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) return List.of();
        List<ImageInput> result = new ArrayList<>();
        long totalBytes = 0;
        for (ChatAttachment att : attachmentRepository.findAllById(attachmentIds)) {
            if (!Objects.equals(att.getUserId(), userId)) continue;
            String ext = att.getFileType() == null ? "" : att.getFileType().toLowerCase();
            if (!VISION_IMAGE_EXTS.contains(ext)) continue;
            String mime = "jpg".equals(ext) || "jpeg".equals(ext) ? "image/jpeg" : "image/" + ext;
            if (result.size() >= MAX_VISION_IMAGES) {
                log.warn("图片数量超过 {} 张，多余部分跳过视觉输入 [attachmentId={}]", MAX_VISION_IMAGES, att.getId());
                break;
            }
            if (att.getFileSize() != null && att.getFileSize() > MAX_VISION_IMAGE_BYTES) {
                log.warn("图片超过 {}MB，跳过视觉输入 [{}]", MAX_VISION_IMAGE_BYTES / 1024 / 1024, att.getFileName());
                continue;
            }
            try {
                byte[] bytes = Files.readAllBytes(Paths.get(att.getStoragePath()));
                if (totalBytes + bytes.length > MAX_VISION_TOTAL_BYTES) {
                    log.warn("图片总量超过上限，跳过视觉输入 [{}]", att.getFileName());
                    continue;
                }
                totalBytes += bytes.length;
                String b64 = Base64.getEncoder().encodeToString(bytes);
                result.add(new ImageInput(att.getFileName(), mime, "data:" + mime + ";base64," + b64));
            } catch (IOException e) {
                log.warn("读取图片失败，跳过视觉输入 [{}]: {}", att.getFileName(), e.getMessage());
            }
        }
        return result;
    }

    /** 视觉模型输入：文件名 + MIME + 可直接放进 image_url.url 的 data URL */
    public record ImageInput(String fileName, String mimeType, String dataUrl) {}

    private String extractContent(Path filePath, String ext, String originalName) {
        try {
            if (IMAGE_EXTS.contains(ext)) {
                return extractImageInfo(filePath, originalName);
            }
            // 非图片仅支持纯文本/Markdown，按 UTF-8 读取，不做文档解析
            return Files.readString(filePath, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("文件内容提取失败 [{}]: {}", originalName, e.getMessage());
            return "[文件内容提取失败: " + e.getMessage() + "]";
        }
    }

    private String extractImageInfo(Path filePath, String originalName) {
        StringBuilder sb = new StringBuilder();
        sb.append("[图片文件: ").append(originalName).append("]\n");
        try {
            BufferedImage image = ImageIO.read(filePath.toFile());
            if (image != null) {
                sb.append("尺寸: ").append(image.getWidth()).append("x").append(image.getHeight()).append(" 像素\n");
            }
        } catch (Exception e) {
            log.warn("读取图片元数据失败: {}", originalName);
        }
        sb.append("说明：这是用户上传的图片，内容已交给视觉模型转写后并入对话上下文。");
        return sb.toString();
    }

    private String formatFileSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / (1024.0 * 1024));
    }
}
