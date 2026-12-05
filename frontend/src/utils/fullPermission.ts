import { ElMessageBox } from 'element-plus';

/**
 * 切换到「完全权限」前的固定提示语（docs/COMMAND_SHELL_MODE_PLAN.md 已定决策）。
 * 完全权限下命令与写文件都不再逐条审批，必须让用户明确知晓后再切换。
 */
export const FULL_PERMISSION_WARNING = '金月将拥有完全权限';

/**
 * 二次确认。取消返回 false，调用方负责把选项回滚到切换前的值。
 */
export async function confirmFullPermission(): Promise<boolean> {
  try {
    await ElMessageBox.confirm(
      `${FULL_PERMISSION_WARNING}，可自动执行命令、修改文件，无需逐条确认。`,
      '切换到完全权限？',
      {
        confirmButtonText: '我已知晓，继续',
        cancelButtonText: '取消',
        type: 'warning',
      },
    );
    return true;
  } catch {
    return false;
  }
}
