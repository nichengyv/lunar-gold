package com.capsule.agentkey.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * R8e：提示词场景自动判定的可调配置。
 *
 * <p>默认行为全部内置于代码，不配也能跑；这里把「总开关」和「意图词表」外置，
 * 方便在真实会话抽样后校准，或一键回退到「全部走 coding」的旧行为，无需改代码重新部署。
 */
@Component
@ConfigurationProperties(prefix = "agent.prompt")
public class AgentPromptProperties {

    private ScenarioDetect scenarioDetect = new ScenarioDetect();

    public ScenarioDetect getScenarioDetect() {
        return scenarioDetect;
    }

    public void setScenarioDetect(ScenarioDetect scenarioDetect) {
        this.scenarioDetect = scenarioDetect;
    }

    public static class ScenarioDetect {

        /** 总开关：false 时所有请求都走 coding 提示词，等同 R8e 之前的行为 */
        private boolean enabled = true;

        /**
         * 出现这些词时判定为 coding 场景。留空则使用代码内置默认词表；
         * 可用环境变量 {@code AGENT_PROMPT_SCENARIO_DETECT_CODING_HINTS} 以逗号覆盖。
         */
        private List<String> codingHints = new ArrayList<>(List.of(
                "代码", "文件", "项目", "目录", "路径", "仓库", "模块", "函数", "方法", "类", "接口",
                "编译", "构建", "测试", "运行", "命令", "终端", "报错", "异常", "日志", "依赖",
                "修复", "重构", "实现", "新增", "删除", "修改", "编辑", "读取", "搜索", "排查",
                "配置", "脚本", "部署", "数据库", "接口文档",
                "git", "bug", "api", "sql", "json", "yaml", "docker"
        ));

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public List<String> getCodingHints() {
            return codingHints;
        }

        public void setCodingHints(List<String> codingHints) {
            this.codingHints = codingHints;
        }
    }
}
