import { describe, it, expect, vi, beforeEach } from 'vitest';
import { defineComponent, h } from 'vue';
import { mount, flushPromises } from '@vue/test-utils';
import RulesPanel from './RulesPanel.vue';
import * as agentApi from '../api/agent';
import * as desktopApi from '../api/desktop';
import type { ProjectRulesState, RuleFile } from '../api/agent';

// CodeMirror 在 jsdom 里观测尺寸成本高，用 textarea 替身验证「编辑器回传内容」的契约
vi.mock('./MarkdownCodeEditor.vue', () => ({
  default: defineComponent({
    name: 'MarkdownCodeEditor',
    props: {
      modelValue: { type: String, default: '' },
      disabled: { type: Boolean, default: false },
      placeholder: { type: String, default: '' }
    },
    emits: ['update:modelValue'],
    setup(props, { emit }) {
      return () => h('textarea', {
        value: props.modelValue,
        disabled: props.disabled || undefined,
        onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLTextAreaElement).value)
      });
    }
  })
}));

vi.mock('../api/agent', () => ({
  getGlobalRuleFiles: vi.fn(),
  saveGlobalRuleFile: vi.fn(),
  deleteGlobalRuleFile: vi.fn(),
  getProjectRuleFiles: vi.fn(),
  saveProjectRuleFile: vi.fn(),
  deleteProjectRuleFile: vi.fn()
}));

vi.mock('../api/desktop', () => ({
  revealPath: vi.fn()
}));

vi.mock('../stores/project', () => ({
  useProjectStore: () => ({
    projects: [{ id: 1, name: '默认项目', workspacePath: 'D:\\ws' }],
    currentProjectId: 1,
    load: vi.fn()
  })
}));

function ruleFile(over: Partial<RuleFile> = {}): RuleFile {
  return {
    name: 'global.md',
    path: 'C:\\data\\rules\\global.md',
    content: '# 全局 Agent 指令',
    chars: 9,
    ...over
  };
}

function projectState(files: RuleFile[] = [ruleFile({
  name: '.lunargold/rules/rules.md',
  path: 'D:\\ws\\.lunargold\\rules\\rules.md',
  content: '构建用 mvn -q compile',
  chars: 14
})]): ProjectRulesState {
  return { workspacePath: 'D:\\ws', files };
}

describe('RulesPanel（设置页 Agent 指令 tab）', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(agentApi.getGlobalRuleFiles).mockResolvedValue([
      ruleFile(),
      ruleFile({
        name: 'style.md',
        path: 'C:\\data\\rules\\style.md',
        content: '- 回答用中文',
        chars: 6
      })
    ]);
    vi.mocked(agentApi.saveGlobalRuleFile).mockImplementation(async (name: string, content: string) =>
      ruleFile({ name, content, chars: content.length, path: `C:\\data\\rules\\${name}` })
    );
    vi.mocked(agentApi.deleteGlobalRuleFile).mockResolvedValue();
    vi.mocked(agentApi.getProjectRuleFiles).mockResolvedValue(projectState());
    vi.mocked(agentApi.saveProjectRuleFile).mockImplementation(
      async (_id: number, name: string, content: string) =>
        ruleFile({ name, content, chars: content.length, path: `D:\\ws\\.lunargold\\rules\\${name}` })
    );
    vi.mocked(agentApi.deleteProjectRuleFile).mockResolvedValue();
    vi.mocked(desktopApi.revealPath).mockResolvedValue(true);
  });

  async function mountPanel() {
    // el-select 在 vitest 里没有全局注册，stub 掉避免解析警告（测试不与下拉交互）
    const wrapper = mount(RulesPanel, {
      global: {
        stubs: {
          'el-select': true,
          'el-option': true,
          'el-button': { inheritAttrs: false, template: '<button v-bind="$attrs"><slot /></button>' }
        }
      }
    });
    await flushPromises();
    return wrapper;
  }

  it('全局规则列出 md 文件，默认选中第一份；未修改时保存禁用', async () => {
    const wrapper = await mountPanel();
    const global = wrapper.find('.rules-global-editor');

    const names = global.findAll('.rules-file-name').map(n => n.text());
    expect(names).toEqual(['global.md', 'style.md']);
    expect(global.find('.rules-path').text()).toBe('C:\\data\\rules\\global.md');

    const editor = global.find('.rules-editor-global').element as HTMLTextAreaElement;
    expect(editor.value).toBe('# 全局 Agent 指令');
    expect(global.find('.rules-save').attributes('disabled')).toBeDefined();
  });

  it('点击另一份全局文件切换编辑对象', async () => {
    const wrapper = await mountPanel();
    const global = wrapper.find('.rules-global-editor');

    await global.findAll('.rules-file-item')[1].trigger('click');
    await flushPromises();

    const editor = global.find('.rules-editor-global').element as HTMLTextAreaElement;
    expect(editor.value).toBe('- 回答用中文');
  });

  it('修改全局内容后保存：调用 saveGlobalRuleFile，dirty 归零', async () => {
    const wrapper = await mountPanel();
    const global = wrapper.find('.rules-global-editor');

    await global.find('.rules-editor-global').setValue('# 全局 Agent 指令\n- 回答用中文');
    await global.find('.rules-save').trigger('click');
    await flushPromises();

    expect(agentApi.saveGlobalRuleFile).toHaveBeenCalledWith('global.md', '# 全局 Agent 指令\n- 回答用中文');
    expect(global.find('.rules-editor-hint').classes()).not.toContain('dirty');
  });

  it('双击全局文件名在资源管理器中打开', async () => {
    const wrapper = await mountPanel();

    await wrapper.find('.rules-global-editor').findAll('.rules-file-item')[0].trigger('dblclick');
    await flushPromises();

    expect(desktopApi.revealPath).toHaveBeenCalledWith('C:\\data\\rules\\global.md');
  });

  it('全局目录为空时提示还没有规则文件', async () => {
    vi.mocked(agentApi.getGlobalRuleFiles).mockResolvedValue([]);
    const wrapper = await mountPanel();
    const global = wrapper.find('.rules-global-editor');

    expect(global.find('.rules-empty').text()).toBe('还没有全局规则文件');
    expect(global.find('.rules-editor-global').exists()).toBe(false);
  });

  it('项目规则与全局同款：列出已有规则文件、可编辑、保存传递相对路径', async () => {
    const wrapper = await mountPanel();
    const project = wrapper.find('.rules-project-editor');

    expect(project.findAll('.rules-file-name').map(n => n.text())).toEqual(['.lunargold/rules/rules.md']);
    const editor = project.find('.rules-editor-project').element as HTMLTextAreaElement;
    expect(editor.value).toBe('构建用 mvn -q compile');

    await project.find('.rules-editor-project').setValue('构建用 mvn -q compile\n前端改动跑 vue-tsc');
    await project.find('.rules-save').trigger('click');
    await flushPromises();

    expect(agentApi.saveProjectRuleFile).toHaveBeenCalledWith(
      1, '.lunargold/rules/rules.md', '构建用 mvn -q compile\n前端改动跑 vue-tsc');
  });

  it('识别工作区已有的 AGENTS.md 与 Cursor 规则，并允许直接编辑', async () => {
    vi.mocked(agentApi.getProjectRuleFiles).mockResolvedValue(projectState([
      ruleFile({
        name: 'AGENTS.md',
        path: 'D:\\ws\\AGENTS.md',
        content: '# 仓库约定',
        chars: 6
      }),
      ruleFile({
        name: '.cursor/rules/style.mdc',
        path: 'D:\\ws\\.cursor\\rules\\style.mdc',
        content: '---\ndescription: 风格\n---\n回答用中文',
        chars: 30
      })
    ]));
    const wrapper = await mountPanel();
    const project = wrapper.find('.rules-project-editor');

    expect(project.findAll('.rules-file-name').map(n => n.text()))
      .toEqual(['AGENTS.md', '.cursor/rules/style.mdc']);

    await project.findAll('.rules-file-item')[1].trigger('click');
    await flushPromises();
    const editor = project.find('.rules-editor-project').element as HTMLTextAreaElement;
    expect(editor.value).toContain('回答用中文');
  });

  it('项目还没有规则文件时提示新建', async () => {
    vi.mocked(agentApi.getProjectRuleFiles).mockResolvedValue(projectState([]));
    const wrapper = await mountPanel();

    expect(wrapper.find('.rules-project-editor').find('.rules-empty').text()).toBe('还没有项目规则文件');
  });
});
