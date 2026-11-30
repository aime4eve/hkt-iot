# dsh-pcb-design — PCB 设计助手技能插件

DSH 本地技能插件：`skills/pcb-design/SKILL.md` 通过 FileSystemSkillProvider 注册进技能目录，加入 desktop / iot-hw 两个 profile（`~/.dsh/profiles/*/package.json` 以 link 依赖 + bundles 注册）。

- 改技能内容：直接编辑 `skills/pcb-design/SKILL.md`，重启会话生效。
- 新增技能：在 `skills/<名字>/SKILL.md` 建（frontmatter 带 name/description）即可，无需改代码。
- `node_modules/@deepseek-ai/dsh-skill-filesystem` 为软链（peer 依赖，宿主运行时也提供同名模块；软链仅为独立 import 测试可用），已 gitignore。

变更记录：2026-11-16 初建（流程：选型→原理图→封装→布局→布线→DRC→JLC 下单，含嘉立创EDA专业版 .epro 自动化待核验项）。
- 2026-11-16 以第二代通讯基座构想完成首次技能验证（见本文件同目录验证报告），补入强电安规/DNP 可选贴装/射频链路预算/认证与打样轮次 4 节。
