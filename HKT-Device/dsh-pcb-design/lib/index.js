/**
 * dsh-pcb-design — PCB 设计助手技能包。
 * skills/ 目录下的技能通过标准 FileSystemSkillProvider 注册进 ctx.skills，
 * 与 embedded-workbench 的注册方式一致：目录内每个 skills/<name>/SKILL.md
 * 自动进入每个会话的技能目录，无需手动拷贝。
 */
import { fileURLToPath } from 'node:url';
import { FileSystemSkillProvider } from '@deepseek-ai/dsh-skill-filesystem';

export const name = 'pcb-design';
export const inject = ['skills'];

const SKILLS_DIR = fileURLToPath(new URL('../skills', import.meta.url));

export function apply(ctx) {
  ctx.skills.registerProvider((control) => {
    return new FileSystemSkillProvider(ctx, control, {
      providerName: 'pcb-design',
      includeDefaultRoots: false,
      customSkillDirs: [SKILLS_DIR],
    });
  });
}
