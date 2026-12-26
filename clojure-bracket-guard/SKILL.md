---
name: clojure-bracket-guard
description: "强制在编辑 Clojure 家族文件（.clj/.cljs/.cljc/.cljd/.edn/.bb）时使用 bracket-safe 流程。禁止直接使用内置 edit/write 工具，改用 rewrite-clj 验证的 safe-edit 与原子写入的 safe-write。支持 --edits-file（零转义 SEARCH/REPLACE 块或 EDN）、歧义分隔符检测、基于行列位置的结构化操作（swap/remove/insert/splice/wrap）、批量替换和模糊匹配。"
---

# Clojure Bracket Guard

## Rule

When working with **any** Clojure-family file — **.clj, .cljs, .cljc, .cljd, .edn, .bb** — you MUST:

1. **Never use the built-in `edit` tool.** Use `safe-edit.clj` instead.
2. **Never use the built-in `write` tool directly on repo files.** Use `safe-write.clj` (atomic validate-then-write) instead. If you must draft with `write_file`, write to a scratch file first and commit it via `safe-write.clj --content-file`.

## Which command to use?

| Scenario | Recommended command | Why |
| :--- | :--- | :--- |
| **Multi-line edit, or code with quotes / `>` / `\` (recommended default)** | `safe-edit.clj --file <f> --edits-file - <<'SAFE_EDIT_EOF'` with `SEARCH/REPLACE` blocks | Zero shell escaping, zero EDN escaping, no separator collision |
| **Multi-file atomic edit** | `safe-edit.clj --edits-file - <<'SAFE_EDIT_EOF'` with `=== FILE: <path>` headers (no `--file`) | Two-phase in-memory validation + atomic writes with rollback |
| Small single-line edit | `safe-edit.clj --file <f> --old '...' --new '...'` (or `--edit`, adding `--sep '|||'` whenever code contains `>`) | Fast and concise; `--edit` rejects ambiguous separators |
| New file or full-file rewrite | `safe-write.clj --file <f> <<'SAFE_WRITE_EOF'` (or `--content-file <scratch>`) | Validates brackets before atomic rename; prevents unvalidated writes like `rules.cljd` |
| Bulk literal replacement | `safe-edit.clj --file <f> --replace-all ...` or `--mapping-file` | Skips uniqueness check across all matches |
| Pure bracket check | `validate.clj --file <f>` / `--code '...'` | Read-only check |

> **Heredoc rule**: ALWAYS single-quote the heredoc delimiter (`<<'SAFE_EDIT_EOF'` / `<<'SAFE_WRITE_EOF'`) so `$VAR`, backticks, quotes, and backslashes are passed verbatim, and make sure the payload does not contain a standalone line equal to the delimiter.

> **Separator ambiguity rule**: `--edit` keeps `>` as its default separator for backward compatibility, but if a spec contains **more than one** occurrence of `--sep` (common in Clojure with `->`, `->>`, `>=`, `[:> Button]`, or HTML strings), `safe-edit.clj` **immediately aborts** with an explicit ambiguity error before touching the file. Use `--sep '|||'` (absent from the code) or switch to `--edits-file -` with `SEARCH/REPLACE` blocks.

## Setup

Requires [babashka](https://github.com/babashka/babashka) (`bb`) on PATH.

Optional: [clojure-lsp](https://clojure-lsp.io/) for `--format` flag.

The scripts are in the `scripts/` directory of this skill. Resolve paths relative to the skill directory.

## Writing — atomic `safe-write.clj`

`safe-write.clj` reads content from stdin (default) or `--content-file <path|->`, validates balanced brackets via `rewrite-clj`, and **only writes atomically** (temp file in target directory + atomic move) when valid. On failure, existing files stay untouched and missing target files are never created.

```bash
bb scripts/safe-write.clj --file src/core.clj <<'SAFE_WRITE_EOF'
(ns core)

(defn greet [name]
  (str "Hello, " name))
SAFE_WRITE_EOF
```

### Write from a staged scratch file

```bash
bb scripts/safe-write.clj --file src/core.clj --content-file /path/to/scratch/core.clj
```

### Options

- `--file <path>`: Target Clojure file (required)
- `--content-file <path|->`: Read content from file or `-` for stdin (default: stdin)
- `--dry-run`: Validate only, do not write
- `--format`: Run `clojure-lsp format` after writing
- `--lint`: Run `clj-kondo` and block only **newly introduced** errors (skips `.cljd` or when `clj-kondo` is absent)
- `--diff`: Print unified diff after the `OK:` line (works with `--dry-run`)
- `--no-mkdir`: Do not create missing parent directories
- `--allow-empty`: Allow writing empty/blank content (rejected by default)

Note: `safe-edit.clj` also supports `--allow-noop` (skip edits whose `:new` text is already uniquely present, exiting 0 with `unchanged` if nothing remains), `--lint`, and `--diff`.

### Standalone validation (`validate.clj`)

```bash
bb scripts/validate.clj --code '<CONTENT>'
bb scripts/validate.clj --file <TARGET_FILE>
```

## Editing — use `safe-edit` instead of `edit`

**Never use the built-in `edit` tool for Clojure-family files.** It writes before validation, so broken brackets are already saved when the error is detected.

`safe-edit` is a feature-complete replacement with added bracket validation. It matches pi-style edit semantics:

- **All edits matched against the original file** (not sequential)
- **Fuzzy matching** — smart quotes, Unicode dashes, special spaces normalized
- **BOM + CRLF handling**
- **Overlap & uniqueness checks**
- **Strict separator ambiguity detection & unknown-argument rejection**
- **Bracket validation via rewrite-clj**

### Multi-line / complex edits — `--edits-file -` with SEARCH/REPLACE blocks (recommended)

Raw `SEARCH/REPLACE` blocks require **zero escaping** (quotes, `\x27`, `#"\\s+"`, `->`, `>=`, `[:> ...]`, `$VAR`, backticks all pass through literally). An empty `REPLACE` section deletes the matched block.

```bash
bb scripts/safe-edit.clj --file src/core.clj --edits-file - <<'SAFE_EDIT_EOF'
<<<<<<< SEARCH
(defn foo [x]
  (>= x 0))
=======
(defn foo [x y]
  (and (>= x 0)
       (re-find #"\s+" y)))
>>>>>>> REPLACE
<<<<<<< SEARCH
(comment "delete me")
=======
>>>>>>> REPLACE
SAFE_EDIT_EOF
```

`--edits-file <path|->` auto-detects format: if the first non-whitespace character is `[`, it parses as an EDN vector (via `clojure.edn/read-string`); otherwise it parses as `SEARCH/REPLACE` blocks.

### Multi-file atomic edits (`=== FILE: <path>`)

Do not pass `--file` in multi-file mode. All files are validated (brackets + optional `--lint`) in memory before any write occurs; writes use atomic temp-file replacement with automatic rollback on failure. EDN vectors where every map includes `:file` are also supported.

```bash
bb scripts/safe-edit.clj --edits-file - <<'SAFE_EDIT_EOF'
=== FILE: src/a.clj
<<<<<<< SEARCH
(def x 1)
=======
(def x 10)
>>>>>>> REPLACE
=== FILE: src/b.clj
<<<<<<< SEARCH
(def y 1)
=======
(def y 20)
>>>>>>> REPLACE
SAFE_EDIT_EOF
```

### Single edit

```bash
bb scripts/safe-edit.clj --file src/core.clj --old 'old text' --new 'new text'
```

### Multiple edits (all matched against original)

```bash
bb scripts/safe-edit.clj --file src/core.clj \
  --edit '(defn foo [x]>(defn foo [x y]' \
  --edit '(+ x 1)>(+ x y 1)'

bb scripts/safe-edit.clj --file src/core.clj \
  --edits '[{:old "(defn foo [x]" :new "(defn foo [x y]"} {:old "(+ x 1)" :new "(+ x y 1)"}]'
```

### Custom separator (when `>` appears in code)

```bash
bb scripts/safe-edit.clj --file src/core.clj --sep '|||' \
  --edit '(-> x|||(->> x'
```

### Format with clojure-lsp

```bash
bb scripts/safe-edit.clj --file src/core.clj --format --old 'old' --new 'new'
```

### Dry run

```bash
bb scripts/safe-edit.clj --dry-run --file src/core.clj --old 'old' --new 'new'
```

## Target-based editing (bypasses text matching)

Use `--target <row:col>` to locate a form by its source position, then
use `--op swap|remove|insert|splice|wrap|replace` for structural operations (unknown `--op` values are rejected). `remove` and `insert` use `rewrite-clj` zipper operations, so delimiter types (`[]`, `{}`, `#{}`), surrounding whitespace, and comments are preserved; `insert` and `wrap` require `--new` to contain exactly one form.

### Swap children (e.g. move docstring before args)

```bash
# Children are 0-indexed: 0=defn, 1=name, 2=argvec, 3=docstring
# Swap children 2 and 3 to move docstring before args vector
bb scripts/safe-edit.clj --file src/core.clj \
  --target "23:1" --op swap --swap "2,3"
```

### Remove child

```bash
bb scripts/safe-edit.clj --file src/core.clj \
  --target "23:1" --op remove --idx 2
```

### Insert child

```bash
bb scripts/safe-edit.clj --file src/core.clj \
  --target "23:1" --op insert --idx 2 --new '"new docstring"'
```

### Splice (remove parent, keep inner form)

```bash
# Unwrap (clj->js ...) → keep inner content
bb scripts/safe-edit.clj --file src/core.clj \
  --target "10:1" --op splice
```

### Wrap (wrap target in outer form)

```bash
bb scripts/safe-edit.clj --file src/core.clj \
  --target "10:1" --op wrap --new '(fn [x] %FORM%)'
```

## Batch editing

### Replace all occurrences (skip uniqueness check)

```bash
bb scripts/safe-edit.clj --file src/core.clj \
  --edit '(m/Color 0xff333333)>theme/text-primary' \
  --edit '(m/Color 0xff777777)>theme/text-hint' \
  --replace-all
```

### Mapping file (for bulk replacements)

File format: `old text||new text` (one per line)

```bash
bb scripts/safe-edit.clj --file src/core.clj \
  --mapping-file color-map.txt
```

### Unwrap by symbol (find form by its first child symbol)

```bash
# Remove (clj->js ...) wrapper from all occurrences
bb scripts/safe-edit.clj --file src/core.cljs \
  --unwrap-symbol "clj->js"
```

## What safe-edit does

1. Rejects unknown arguments, unknown `--op` values, and conflicting edit sources (`--old/--new`, `--edit`, `--edits`, `--edits-file`)
2. Parses edit specs (checks separator ambiguity in `--edit`, auto-detects single/multi-file EDN vs `SEARCH/REPLACE` blocks in `--edits-file`)
3. Reads target file(s) (strips BOM, detects line endings)
4. Finds all oldText matches against the original (fuzzy-aware; emits `NOTE: fuzzy match used ...` to stderr when fuzzy matching triggers)
5. Checks for overlaps and duplicate matches (lists line numbers for duplicates, and prints closest-match / already-applied hints when an edit is not found)
6. Supports `--allow-noop` to skip edits already uniquely present (exits 0 with `unchanged` without writing when all edits are no-ops)
7. Applies replacements in reverse order (stable offsets)
8. Restores BOM and original line endings
9. Validates the result with rewrite-clj; on failure, attributes culprit edit(s) and prints context lines around the error
10. **If `--lint`**: runs `clj-kondo` on old and new content and blocks only newly introduced errors
11. **If valid**: writes back (multi-file mode validates all files in memory first, then writes atomically with rollback on error)
12. **If `--format`**: runs `clojure-lsp format` on the file(s)
13. **If `--diff`**: prints unified diff after the `OK:` line (also works with `--dry-run`)
14. **If invalid**: prints error, **file(s) NOT modified**, exits 1

## On Failure

1. Report the error to the user
2. If `safe-edit` reports `culprit: edits[i]`, inspect and fix that specific edit first
3. If `safe-edit` reports `closest match starts at line N`, `read_file` those lines to verify the exact text before retrying
4. Fix the bracket / separator / lint / format issue
5. Re-run `safe-edit.clj` or `safe-write.clj`
6. Only proceed after successful edit

## Enforcement hook (`hooks/pretooluse-guard.bb`)

`hooks/pretooluse-guard.bb` enforces the bracket-safe workflow at the tool layer (`PreToolUse`) for both **Antigravity** and **Claude Code**. It denies direct `write_file`/`edit_file` (or `Edit`/`MultiEdit`/`Write`) calls targeting `.clj/.cljs/.cljc/.cljd/.edn/.bb` files outside staging paths (`/scratch/`, `/tmp/`, `/private/tmp/`, `/var/folders/`), and fails open on unexpected input.

### Antigravity (`~/.gemini/config/hooks.json`)

```json
{
  "clojure-bracket-guard": {
    "PreToolUse": [
      {
        "matcher": "write_file",
        "hooks": [{"type": "command", "command": "bb ~/.agents/skills/clojure-bracket-guard/hooks/pretooluse-guard.bb", "timeout": 10}]
      },
      {
        "matcher": "edit_file",
        "hooks": [{"type": "command", "command": "bb ~/.agents/skills/clojure-bracket-guard/hooks/pretooluse-guard.bb", "timeout": 10}]
      }
    ]
  }
}
```

### Claude Code (`~/.claude/settings.json`)

Add under `hooks.PreToolUse`:

```json
{
  "matcher": "Edit|MultiEdit|Write",
  "hooks": [{"type": "command", "command": "bb ~/.agents/skills/clojure-bracket-guard/hooks/pretooluse-guard.bb", "timeout": 10}]
}
```

### Disable the hook

Set `"enabled": false` under `"clojure-bracket-guard"` in `~/.gemini/config/hooks.json` (or remove the entry from `hooks.json` / `~/.claude/settings.json`).

## Common LLM Bracket Mistakes

- Missing closing `)` at the end of `defn`, `let`, `if`, etc.
- Extra `]` or `}` from miscounting nested structures
- Unclosed string literals containing brackets
- Mismatched bracket types (e.g., `(let [x 1) ...)`)
