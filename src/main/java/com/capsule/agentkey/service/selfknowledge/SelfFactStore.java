package com.capsule.agentkey.service.selfknowledge;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * 加载金月自我事实集合。
 *
 * <p>v1 只提供结构化事实与按需加载，不把全部事实注入系统提示词。
 */
@Service
public class SelfFactStore {

    private static final String RESOURCE = "selfknowledge/self-facts.json";

    private final ObjectMapper objectMapper;

    public SelfFactStore(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 从 classpath 读取当前版本的自我事实。 */
    public List<SelfFactClaim> loadClaims() {
        try (InputStream input = Thread.currentThread()
                .getContextClassLoader()
                .getResourceAsStream(RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("self knowledge facts not found: " + RESOURCE);
            }
            return objectMapper.readValue(input, new TypeReference<List<SelfFactClaim>>() {
            });
        } catch (IOException e) {
            throw new UncheckedIOException("failed to load self knowledge facts", e);
        }
    }
}
