import { describe, expect, it, vi } from 'vitest';
import { mount } from '@vue/test-utils';
import { nextTick } from 'vue';
import ComposerFace from './ComposerFace.vue';

describe('ComposerFace', () => {
  it('点击圆脸切换输入区，并提供对应无障碍状态', async () => {
    const wrapper = mount(ComposerFace, { props: { expanded: false } });
    const face = wrapper.get('.composer-face');

    expect(face.attributes('aria-label')).toBe('展开输入框');
    expect(face.attributes('aria-expanded')).toBe('false');
    await face.trigger('click');
    expect(wrapper.emitted('toggle')).toHaveLength(1);

    await wrapper.setProps({ expanded: true });
    expect(face.attributes('aria-label')).toBe('收起输入框');
    expect(face.attributes('aria-expanded')).toBe('true');
    expect(face.attributes('aria-controls')).toBe('chat-composer-bubble');
  });

  it('竖条眼跟随指针移动，窗口失焦后回正', async () => {
    const wrapper = mount(ComposerFace, {
      props: { expanded: false },
      attachTo: document.body
    });
    const face = wrapper.get('.composer-face');
    const faceElement = face.element as HTMLButtonElement;
    vi.spyOn(faceElement, 'getBoundingClientRect').mockReturnValue({
      left: 0,
      top: 0,
      width: 64,
      height: 64,
      right: 64,
      bottom: 64,
      x: 0,
      y: 0,
      toJSON: () => ({})
    });

    window.dispatchEvent(new MouseEvent('pointermove', { clientX: 96, clientY: 32 }));
    await nextTick();
    expect(faceElement.style.getPropertyValue('--gaze-x')).toBe('4px');
    expect(faceElement.style.getPropertyValue('--gaze-y')).toBe('0px');

    window.dispatchEvent(new MouseEvent('pointermove', { clientX: 32, clientY: -32 }));
    await nextTick();
    expect(faceElement.style.getPropertyValue('--gaze-x')).toBe('0px');
    expect(faceElement.style.getPropertyValue('--gaze-y')).toBe('-4px');

    window.dispatchEvent(new Event('blur'));
    await nextTick();
    expect(faceElement.style.getPropertyValue('--gaze-x')).toBe('0px');
    expect(faceElement.style.getPropertyValue('--gaze-y')).toBe('0px');
    wrapper.unmount();
  });
});
