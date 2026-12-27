package com.capsule.agentkey.util;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;
import org.springframework.web.multipart.MultipartFile;

import java.util.Set;

/**
 * 聊天附件上传统一校验：扩展名白名单。
 *
 * <p>知识库文档解析与内容嗅探（Tika/POI/PDFBox）已随文档知识库板块剥离，
 * 当前附件只支持图片与纯文本文件：图片只转为视觉输入，文本只按 UTF-8 读取，
 * 不再交给任何文档解析器或执行引擎，因此只需卡住扩展名白名单。</p>
 */
public final class FileUploadValidator {

    private FileUploadValidator() {}

    /** 聊天附件允许的扩展名：纯文本 + 图片（不解析 PDF/Word/Excel） */
    private static final Set<String> ATTACHMENT_EXTS = Set.of(
            "txt", "md", "jpg", "jpeg", "png", "gif", "bmp", "webp");

    /**
     * 校验聊天附件上传（支持纯文本 + 图片）。
     * @return 通过校验后的扩展名（小写）
     */
    public static String validateAttachment(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "上传文件不能为空");
        }
        String originalName = file.getOriginalFilename();
        if (originalName == null || !originalName.contains(".")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "文件名格式不正确");
        }
        String ext = originalName.substring(originalName.lastIndexOf('.') + 1).toLowerCase();
        if (!ATTACHMENT_EXTS.contains(ext)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不支持的文件类型 ." + ext + "，仅支持：" + String.join(", ", ATTACHMENT_EXTS));
        }
        return ext;
    }
}
