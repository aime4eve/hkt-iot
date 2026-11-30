# 03-知识图谱

对 5 份规划文档（位于 `../../01-plans/`）构建知识图谱的实验（2026-08-06）：155 实体、1195 三元组。

## 文件清单

| 文件 | 作用 |
| --- | --- |
| `lorawan-kg-analysis.md` | 跨文档分析报告：5 种市场规模口径矛盾、第一优先产品分歧、技术方案共识 |
| `lorawan-kg-generate.py` | TTL 生成脚本（数据硬编码在脚本内，不读取源文档） |
| `lorawan-kg.ttl` | 生成的图谱数据（581 blocks） |
| `lorawan-kg-web.html` | 图谱 Web 展示页 |

## 再生成

```bash
python3 lorawan-kg-generate.py   # 输出到脚本同目录 lorawan-kg.ttl
```

> 2026-10-01 修正：脚本输出路径原为 `parent.parent/data/`（会把 TTL 写到工作区外），已改为脚本同目录，重新生成与原文件逐字节一致。
> 脚本内 doc1–doc5 的文件名是 2026-08-06 的来源登记（历史元数据），源文档现位于 `../../01-plans/`，文件名未改动。

SPARQL 端点与分析时的系统快照见 `lorawan-kg-analysis.md`（172.22.1.123:13031，内网地址，可用性不保证）。
