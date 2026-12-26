# clojure-skills

![bracket-guard CI](https://github.com/zhaoyul/clojure-skills/actions/workflows/clojure-bracket-guard.yml/badge.svg)

一个可复用的 Clojure agent skills 仓库。  
A repository of reusable Clojure-oriented agent skills.

## 安装 / Install

### 安装整个仓库（所有 skills）

```sh
npx skills@latest add zhaoyul/clojure-skills
```

### 单独安装某个 skill

```sh
# Clojure REPL 评估工具
npx skills@latest add zhaoyul/clojure-skills --skill clojure-repl-eval

# 括号修复工具
npx skills@latest add zhaoyul/clojure-skills --skill clj-paren-repair

# 全栈开发 skill
npx skills@latest add zhaoyul/clojure-skills --skill clojure-fullstack-skill

# 括号守卫（编辑前验证 + 格式化）
npx skills@latest add zhaoyul/clojure-skills --skill clojure-bracket-guard
```

安装后，skills 会被加入到你的本地 skills 环境中。  
After installation, the skills become available in your local skills environment.

## 当前包含的 skills / Included skills

| Skill | Description |
|---|---|
| `clojure-fullstack-skill` | 面向 Kit + Reagent + ClojureDart 全栈项目的开发 skill |
| `clojure-repl-eval` | 通过 nREPL 评估 Clojure 代码，验证编译、测试函数 |
| `clj-paren-repair` | 修复 Clojure/ClojureDart 括号不匹配问题，自动格式化 |
| `clojure-bracket-guard` | 编辑前验证括号平衡；`safe-edit`（零转义 SEARCH/REPLACE 块、歧义分隔符检测）+ `safe-write`（原子写入） |

## `clojure-fullstack-skill`

这是一个面向全栈 Clojure 项目的开发 skill，适合以下组合：

This is a full-stack Clojure development skill for projects that combine:

- Kit framework backend
- Reagent + Ant Design web frontend
- shared `.cljc` contracts
- ClojureDart + Flutter mobile
- `AGENTS.md`-driven workflows

它适合后端、前端、共享契约、移动端协同开发，也适合做架构检查、代码生成、重构、测试与调试。  
It is useful for backend, frontend, shared-contract, and mobile work, as well as architecture review, code generation, refactoring, testing, and debugging.

### 使用示例 / Example prompts

- `Use the clojure-fullstack-skill to scaffold a new Kit + Reagent + ClojureDart app.`
- `Use clojure-fullstack-skill to add a patient search page with a Kit API and Reagent frontend.`
- `Use clojure-fullstack-skill to review this full-stack Clojure codebase and suggest a safer AGENTS.md workflow.`
- `Use clojure-fullstack-skill to implement shared .cljc API contracts for backend, web, and mobile.`

## `clojure-repl-eval`

通过 nREPL 评估 Clojure 代码的 skill。适合：

- 验证编辑后的文件是否能编译
- 交互式测试函数行为
- 调试代码
- 在提交前验证改动

### 使用示例 / Example prompts

- `Use clojure-repl-eval to test if my namespace compiles.`
- `Use clojure-repl-eval to discover nREPL ports and evaluate expressions.`

## `clj-paren-repair`

修复 Clojure/ClojureDart 括号不匹配问题的 skill。适合：

- 编译失败时的 delimiter 错误修复
- 跳出 "Paren Edit Death Loop"
- 大量编辑后的快速格式化

### 使用示例 / Example prompts

- `Use clj-paren-repair to fix the delimiter error in src/core.clj.`

## `clojure-bracket-guard`

编辑/新建 Clojure 代码时，在写入前验证括号平衡的 skill，是内置 edit/write 工具的安全替代。适合：

- LLM 编辑或新建 `.clj/.cljs/.cljc/.cljd/.edn/.bb` 文件时防止括号不匹配
- **`safe-write.clj` 原子写入**：通过 stdin heredoc 或 `--content-file` 读取内容，`rewrite-clj` 校验通过后才在目标目录创建临时文件并原子替换，失败时不破坏原文件也不创建新文件
- **`--edits-file -` 零转义 `SEARCH/REPLACE` 块与多文件原子事务**：配合单引号 heredoc `<<'SAFE_EDIT_EOF'` 同时避开 shell 与 EDN 双层转义（也自动识别 EDN 向量）；使用 `=== FILE: <path>` 或 EDN `:file` 支持多文件两阶段校验与原子回滚
- **括号错误归因、`--lint` 与 `--diff`**：括号校验失败时自动定位肇事 `edits[i]` 并展示上下文；`--lint` 仅拦截本次修改新引入的 `clj-kondo` error；`--diff` 输出 unified diff
- **歧义分隔符检测**：`--edit` 保留默认分隔符 `>`，若同一 spec 中出现多次分隔符则直接报错并提示修复，避免误报括号错误或静默切错
- **防呆校验**：拒绝未知 CLI 参数、未知 `--op` 及互斥冲突的编辑来源；支持 `--allow-noop` 跳过已生效修改
- **可操作匹配提示**：找不到原文时输出最近似行号与首处差异（或已生效提示），重复匹配列出全部行号，模糊匹配在 stderr 提示
- **AST 操作保留括号与注释**：`--op remove/insert` 改用 `rewrite-clj` zipper，不再破坏 `[]`/`{}`/`#{}` 与注释
- **PreToolUse 强制拦截 hook**：`hooks/pretooluse-guard.bb` 可同时用于 Antigravity 与 Claude Code，拦截对仓库内 Clojure 文件的内置写/改工具
- 支持 fuzzy matching（智能引号、Unicode 破折号、特殊空格）、CRLF/BOM 透明处理及可选 `clojure-lsp` 格式化

核心理念：把错误消灭在写入之前，而不是写入后修复。

A safe replacement for built-in edit/write tools on Clojure-family files. Validates bracket balance before writing. Features:

- **Atomic `safe-write.clj`**: reads from stdin heredoc or `--content-file`, validates via `rewrite-clj`, and atomically renames into place only when valid
- **Zero-escaping `--edits-file -` & multi-file atomic transactions**: avoids both shell and EDN escaping with `<<'SAFE_EDIT_EOF'`; use `=== FILE: <path>` headers (or EDN `:file` keys) for two-phase validation and atomic writes with rollback
- **Culprit attribution, `--lint` & `--diff`**: attributes bracket failures to individual edits with line context; `--lint` blocks only newly introduced `clj-kondo` errors; `--diff` prints unified diffs
- **Ambiguous separator detection**: `--edit` keeps `>` as default, but rejects specs containing more than one occurrence of `--sep` with a clear error before touching the file
- **Unknown-argument, unknown-`--op` & conflicting-source rejection**, plus `--allow-noop` for already-applied edits
- **Actionable match diagnostics**: closest-match line/diff and already-applied hints on miss, line numbers on duplicates, and stderr `NOTE` when fuzzy matching triggers
- **Delimiter-preserving AST ops**: `--op remove/insert` use `rewrite-clj` zippers to preserve `[]`/`{}`/`#{}` and comments
- **Enforcement hook (`hooks/pretooluse-guard.bb`)**: `PreToolUse` guard for both Antigravity and Claude Code blocking direct built-in edit/write calls on Clojure files outside staging paths
- Fuzzy matching (smart quotes, Unicode dashes, special spaces), CRLF/BOM transparent handling, optional `clojure-lsp` formatting
- All edits matched against original file (pi-style semantics)

Core idea: prevent bracket errors before writing, rather than fixing them after.

### 示例 / Example

```sh
# 零转义多行编辑 / Zero-escaping multi-line edit
bb clojure-bracket-guard/scripts/safe-edit.clj --file src/core.clj --edits-file - <<'SAFE_EDIT_EOF'
<<<<<<< SEARCH
(defn foo [x]
  (>= x 0))
=======
(defn foo [x y]
  (and (>= x 0)
       (re-find #"\s+" y)))
>>>>>>> REPLACE
SAFE_EDIT_EOF

# 原子写入新文件 / Atomic validate-then-write
bb clojure-bracket-guard/scripts/safe-write.clj --file src/new.clj <<'SAFE_WRITE_EOF'
(ns new)
(defn greet [x] (str "hi " x))
SAFE_WRITE_EOF
```

### 测试 / Tests

```sh
bb clojure-bracket-guard/tests/run_tests.bb

# 可选环境变量开启基线差分、历史回放与真实仓库差分测试
BASELINE_DIR=/path/to/baseline \
HIST_SPECS_JSON=/path/to/specs.json \
REAL_REPO_DIR=/path/to/clj-repo \
  bb clojure-bracket-guard/tests/run_tests.bb
```

### 使用示例 / Example prompts

- `Use clojure-bracket-guard to edit src/core.clj — change the add function to accept 3 args.`
- `Use clojure-bracket-guard to refactor the greet function and format the result.`

## 仓库结构 / Repository layout

```text
clojure-fullstack-skill/
  README.md
  SKILL.md
  manifest.txt
  examples/
  references/

clojure-repl-eval/
  SKILL.md

clj-paren-repair/
  SKILL.md

.github/
  workflows/
    clojure-bracket-guard.yml  # CI（Babashka + clj-kondo + zsh）

clojure-bracket-guard/
  SKILL.md
  hooks/
    pretooluse-guard.bb  # PreToolUse 强制拦截（Antigravity / Claude Code）
  scripts/
    validate.clj         # 括号验证
    safe-edit.clj        # 安全编辑（替代内置 edit）
    safe-write.clj       # 原子写入（替代内置 write）
  tests/
    run_tests.bb         # 回归与差分测试套件
```

## 说明 / Notes

- `SKILL.md` 是主要 skill 定义文件。 / `SKILL.md` is the main skill definition.
- `README.md` 提供 skill 的简要介绍。 / `README.md` provides a short overview.
- `examples/` 包含示例 prompts。 / `examples/` contains example prompts.
- `references/` 包含补充参考资料。 / `references/` contains supporting reference material.
- `manifest.txt` 列出打包内容。 / `manifest.txt` lists packaged files.

## GitHub

- Repository: <https://github.com/zhaoyul/clojure-skills>
