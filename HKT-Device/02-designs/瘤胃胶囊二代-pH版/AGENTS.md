# Repository Guidelines

## Project Overview

Hardware R&D planning workspace for a rumen pH sensing capsule, extending an existing temperature/motility bolus platform. Contains research documents, competitive intelligence, literature, and design assets — not production source code.

## Project Structure & Module Organization

- Root `.md` files are primary deliverables, dated `YYYY-MM-DD-topic.md`. Master documents: `2026-10-01-瘤胃pH胶囊硬件设计规划.md` and `2026-10-01-瘤胃pH传感胶囊实现方案.md`.
- `AI方案对照/` — side-by-side AI consultation outputs (DeepSeek, Kimi, Doubao) with raw conversation transcripts (`.txt`).
- `竞品资料/` — competitor datasheets, photos, and profiles (e.g., smaXtec pH Bolus SX.2).
- `文献库/` — primary academic literature (PDFs and extracted text) with a README index.
- `外观概念/` — design assets in numbered subdirectories (`01-设计基准` through `07-原理与架构`) plus `脚本/` with parameterized Python generators.
- `客户需求/` — customer requirements documents and satisfaction analysis.
- `README.md` — reading order, core conclusions, and the active verification checklist (待核验清单).

## Build, Test, and Development Commands

No build system or test runner applies. Key workflows:

- Regenerate diagrams: run scripts in `外观概念/脚本/` (Python, self-contained).
- After substantive edits, update `README.md` (reading order, checklist status, 演进记录).

## Writing Style & Naming Conventions

- Documents are written in Chinese with technical terms in English where standard (e.g., LoRaWAN, ISFET, IrOx).
- File naming: `YYYY-MM-DD-topic-name.md` for dated deliverables.
- Every factual claim must cite its source. Unverified items belong in the README 待核验清单, not stated as conclusions.

## Verification Guidelines

- Cross-check external report claims against primary literature before promoting to conclusions. Record results in a dated 核实结论 document.
- When updating master documents, append a change entry at the file's end rather than silently rewriting sections.

## Commit & Change Guidelines

This workspace is not currently under Git version control. If synchronized to a Git repository, use concise conventional-style messages (e.g., `docs: update hardware plan to v2.3`, `research: add QLD field trial paper`). Group related document and asset changes in a single commit.

## Knowledge Base Sync

After completing significant research or making key decisions, record conclusions, decisions, progress, and pitfalls in the team Obsidian knowledge base under `10-Projects/瘤胃胶囊二代-pH版调研/`. Do not store credentials or sensitive vendor pricing in this workspace.
