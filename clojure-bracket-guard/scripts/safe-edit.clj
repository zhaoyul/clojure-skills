#!/usr/bin/env bb
;; Safe edit for Clojure files: validate brackets before writing.
;;
;; Feature-complete replacement for pi's built-in edit tool, plus:
;;   - Bracket validation via rewrite-clj
;;   - Dry-run mode
;;   - Custom separator for --edit (with ambiguity check)
;;   - --edits-file <path|-> supporting EDN vectors and raw SEARCH/REPLACE blocks
;;
;; Single edit:
;;   bb safe-edit.clj --file src/core.clj --old 'old text' --new 'new text'
;;
;; Multiple edits (all matched against original file, applied in reverse order):
;;   bb safe-edit.clj --file src/core.clj \
;;     --edit 'old1>new1' \
;;     --edit 'old2>new2'
;;
;; Or with raw SEARCH/REPLACE blocks via stdin (zero shell/EDN escaping):
;;   bb safe-edit.clj --file src/core.clj --edits-file - <<'SAFE_EDIT_EOF'
;;   <<<<<<< SEARCH
;;   (old code)
;;   =======
;;   (new code)
;;   >>>>>>> REPLACE
;;   SAFE_EDIT_EOF
;;
;; Or with EDN vector (via --edits or --edits-file):
;;   bb safe-edit.clj --file src/core.clj \
;;     --edits '[{:old "a" :new "b"} {:old "c" :new "d"}]'
;;
;; Options:
;;   --file <path>          Target Clojure file
;;   --old  <string>        Exact text to find and replace (single edit, backward compat)
;;   --new  <string>        Replacement text (single edit, backward compat)
;;   --edit <spec>          Edit spec "old>new" (repeatable; errors if sep appears >1 time)
;;   --edits <edn>          EDN vector of {:old :new} maps
;;   --edits-file <path|->  Read edits from file or stdin ("-"); auto-detects EDN vs SEARCH/REPLACE blocks
;;   --dry-run              Only validate, don't write
;;   --sep <str>            Separator for --edit (default: ">")
;;   --format               Format file with clojure-lsp after editing
;;   --replace-all          Replace all occurrences (skips uniqueness check)
;;   --allow-noop           Skip edits whose :new is already present (exit 0 if unchanged)
;;   --lint                 Run clj-kondo; block only newly introduced errors
;;   --diff                 Print unified diff after OK line (works with --dry-run)
;;   --mapping-file <path>  File of "old||new" lines for bulk replacements
;;   --unwrap-symbol <sym>  Unwrap form by its first child symbol
;;   --target <row:col>     Parse file via rewrite-clj, find form at "row:col" position,
;;                          and replace/transform via --op (swap|remove|insert|splice|wrap).

(require '[rewrite-clj.parser :as p]
         '[rewrite-clj.zip :as z]
         '[rewrite-clj.node :as n]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[babashka.fs :as fs]
         '[clojure.java.shell :refer [sh]])

;; ============================================================
;; Validation (rewrite-clj)
;; ============================================================

(defn validate-code [code]
  (if (str/blank? code)
    {:valid true}
    (try
      (p/parse-string-all code)
      {:valid true}
      (catch Exception e
        {:valid false
         :error (.getMessage e)}))))

;; ─── AST-based target editing (bypasses shell-encoding issues in --old) ───

(defn node-position
  "Return [row col] of zipper node (1-based)."
  [zloc]
  (when zloc
    (vec (z/position zloc))))

(defn node-end-position
  "Return [end-row end-col]."
  [zloc]
  (when zloc
    (let [[[_ _] [er ec]] (z/position-span zloc)]
      [er ec])))

(defn find-zloc-by-position
  "Find the deepest zloc at or containing [target-row target-col]."
  [zloc [target-row target-col]]
  (loop [z zloc]
    (if-not z
      nil
      (let [[r c] (node-position z)
            [er ec] (node-end-position z)]
        (cond
          ;; Exact match at start position
          (and (= r target-row) (= c target-col))
          z
          ;; Target is before this node, skip right
          (or (< target-row r)
              (and (= target-row r) (< target-col c)))
          (recur (z/right z))
          ;; Target is after this node, skip right
          (or (> target-row er)
              (and (= target-row er) (> target-col ec)))
          (recur (z/right z))
          ;; Target is inside this node, go deeper
          :else
          (if-let [child (z/down z)]
            (or (find-zloc-by-position child [target-row target-col])
                z)
            z))))))

(defn node-text
  "Get full text of the node at zloc."
  [zloc]
  (n/string (z/node zloc)))

(defn replace-by-target
  "Parse file, find form at node-id (\"row:col\"), replace it with new-form.
   Returns {:old_text ... :new_text ... :old_range ...} or throws."
  [content target-id new-form-text]
  (let [[row col] (map parse-long (str/split target-id #":"))
        zloc (z/of-string content {:track-position? true})
        target-zloc (find-zloc-by-position zloc [row col])]
    (when-not target-zloc
      (throw (ex-info (str "Target not found at position " target-id) {})))
    (let [old-text (node-text target-zloc)
          new-node (p/parse-string-all new-form-text)
          replaced (z/replace target-zloc new-node)
          new-content (z/root-string replaced)]
      {:old_text old-text
       :new_text new-form-text
       :old_range [(node-position target-zloc) (node-end-position target-zloc)]
       :base-content content
       :new-content new-content})))

;; ─── Child operations (insert/remove/swap) ───

(defn- list-children
  "Get all child nodes of target as a vector."
  [target-zloc]
  (loop [c (z/down target-zloc) acc []]
    (if c
      (recur (z/right c) (conj acc (z/node c)))
      acc)))

(defn swap-children
  "Swap two children at indices a and b within the target form.
   Preserves original whitespace/formatting by using node positions.
   Indices are 0-based (0 = defn, 1 = name, 2 = first arg, etc.)"
  [content target-id idx-a idx-b]
  (let [[row col] (map parse-long (str/split target-id #":"))
        zloc (z/of-string content {:track-position? true})
        target-zloc (find-zloc-by-position zloc [row col])]
    (when-not target-zloc
      (throw (ex-info (str "Target not found at " target-id) {})))
    (let [old-text (node-text target-zloc)
          a-min (min idx-a idx-b)
          b-max (max idx-a idx-b)]
      ;; Walk children to get their source positions
      (let [child-data (loop [c (z/down target-zloc) idx 0 acc []]
                         (if c
                           (let [start-pos (z/position c)
                                 end-pos (second (z/position-span c))
                                 node (z/node c)]
                             (recur (z/right c) (inc idx)
                                    (conj acc {:node node
                                               :start start-pos
                                               :end end-pos
                                               :text (n/string node)
                                               :idx idx})))
                           acc))
            a-data (nth child-data a-min)
            b-data (nth child-data b-max)]
        (when (or (nil? a-data) (nil? b-data))
          (throw (ex-info (str "Child index out of range: " idx-a " " idx-b) {})))
        ;; Convert positions to character offsets
        (let [lines (str/split-lines content)
              pos->offset (fn [[r c]]
                            (+ (dec c)
                               (reduce + 0 (map #(+ (count %) 1)
                                               (take (dec r) lines)))))
              a-start (pos->offset (:start a-data))
              a-end (pos->offset (:end a-data))
              b-start (pos->offset (:start b-data))
              b-end (pos->offset (:end b-data))
              ;; Extract gaps from source
              form-start (pos->offset (z/position target-zloc))
              form-end (pos->offset (second (z/position-span target-zloc)))
              form-text (subs content form-start form-end)
              ;; Adjust offsets to be relative to form-text
              rel-a-start (- a-start form-start)
              rel-a-end (- a-end form-start)
              rel-b-start (- b-start form-start)
              rel-b-end (- b-end form-start)
              a-gap-start (min rel-a-start rel-b-start)
              b-gap-end (max rel-a-end rel-b-end)
              ;; Which child comes first in source?
              first-is-a (< rel-a-start rel-b-start)
              ;; Gaps based on source order
              gap1 (subs form-text 0 (if first-is-a rel-a-start rel-b-start))
              mid (subs form-text (if first-is-a rel-a-end rel-b-end) (if first-is-a rel-b-start rel-a-start))
              gap2 (subs form-text (if first-is-a rel-b-end rel-a-end))
              ;; Rebuild with swapped nodes
              new-form-text (str gap1
                                (if first-is-a (:text b-data) (:text a-data))
                                mid
                                (if first-is-a (:text a-data) (:text b-data))
                                gap2)
              new-node (p/parse-string-all new-form-text)
              replaced (z/replace target-zloc new-node)]
          {:old_text old-text
           :new_text (z/root-string replaced)
           :base-content content
           :new-content (z/root-string replaced)})))))

(defn- parse-single-form
  "Parse text expecting exactly one non-whitespace/non-comment Clojure form."
  [text]
  (let [forms (->> (p/parse-string-all text)
                   n/children
                   (remove #(or (n/whitespace? %) (n/comment? %))))]
    (when (not= 1 (count forms))
      (throw (ex-info "--new must contain exactly one form" {})))
    (first forms)))

(defn- nth-child-zloc
  "Navigate to the idx-th (0-based) child zloc of target-zloc, or nil if out of range."
  [target-zloc idx]
  (when (and (some? idx) (>= idx 0))
    (loop [c (z/down target-zloc) i 0]
      (cond
        (nil? c) nil
        (= i idx) c
        :else (recur (z/right c) (inc i))))))

(defn remove-child
  "Remove child at index from the target form, preserving delimiters, whitespace, and comments."
  [content target-id idx]
  (let [[row col] (map parse-long (str/split target-id #":"))
        zloc (z/of-string content {:track-position? true})
        target-zloc (find-zloc-by-position zloc [row col])]
    (when-not target-zloc
      (throw (ex-info (str "Target not found at " target-id) {})))
    (let [old-text (node-text target-zloc)
          child-z  (nth-child-zloc target-zloc idx)]
      (when-not child-z
        (throw (ex-info (str "Child index out of range: " idx) {})))
      (let [new-content (z/root-string (z/remove child-z))]
        {:old_text old-text
         :new_text new-content
         :base-content content
         :new-content new-content}))))



(defn splice-form
  "Splice (unparent) the target form: replace its parent list with the target itself.
   E.g., (foo (bar (target)))  with target at (target) -> (foo (target))
   Useful for removing unnecessary wrappers like (clj->js ...)."
  [content target-id]
  (let [[row col] (map parse-long (str/split target-id #":"))
        zloc (z/of-string content {:track-position? true})
        target-zloc (find-zloc-by-position zloc [row col])]
    (when-not target-zloc
      (throw (ex-info (str "Target not found at " target-id) {})))
    (let [parent (z/up target-zloc)]
      (when-not parent
        (throw (ex-info "Cannot splice: target has no parent" {})))
      (let [old-parent-text (node-text parent)
            node (z/node target-zloc)
            replaced (z/replace parent node)]
        {:old_text old-parent-text
         :new_text (z/root-string replaced)
         :base-content content
         :new-content (z/root-string replaced)}))))

(defn wrap-form
  "Wrap target form in a wrapper template.
   Wrapper must contain exactly one %FORM% placeholder."
  [content target-id wrapper-text]
  (when-not (str/includes? wrapper-text "%FORM%")
    (throw (ex-info "Wrapper must contain %FORM% placeholder" {})))
  (let [[row col] (map parse-long (str/split target-id #":"))
        zloc (z/of-string content {:track-position? true})
        target-zloc (find-zloc-by-position zloc [row col])]
    (when-not target-zloc
      (throw (ex-info (str "Target not found at " target-id) {})))
    (let [old-text (node-text target-zloc)
          full-text (str/replace wrapper-text "%FORM%" old-text)
          new-node (parse-single-form full-text)
          replaced (z/replace target-zloc new-node)
          new-content (z/root-string replaced)]
      {:old_text old-text
       :new_text new-content
       :base-content content
       :new-content new-content})))

(defn unwrap-by-symbol
  "Find a form by its first child symbol and unwrap it.
   E.g., find (clj->js ...) and replace it with its inner content.
   Uses z/find-value to locate, bypassing position tracking issues in babashka."
  [content sym-str]
  (let [sym (symbol sym-str)
        zloc (z/of-string content)
        found (z/find-value zloc z/next sym)]
    (if-not found
      (throw (ex-info (str "Symbol not found: " sym-str) {}))
      (let [parent (z/up found)]
        (if-not parent
          (throw (ex-info (str sym-str " has no parent to unwrap") {}))
          (let [inner (-> parent z/down z/right)]
            (if-not inner
              (throw (ex-info (str sym-str " wrapper has no content") {}))
              (let [old-text (n/string (z/node parent))
                    replaced (z/replace parent (z/node inner))]
                {:old_text old-text
                 :new_text (z/root-string replaced)
                 :base-content content
                 :new-content (z/root-string replaced)}))))))))

(defn insert-child
  "Insert new-form-text as child at index in the target form, preserving delimiters, whitespace, and comments."
  [content target-id idx new-form-text]
  (let [[row col] (map parse-long (str/split target-id #":"))
        zloc (z/of-string content {:track-position? true})
        target-zloc (find-zloc-by-position zloc [row col])]
    (when-not target-zloc
      (throw (ex-info (str "Target not found at " target-id) {})))
    (let [old-text (node-text target-zloc)
          new-node (parse-single-form new-form-text)
          child-z  (nth-child-zloc target-zloc idx)
          updated  (if child-z
                     (z/insert-left child-z new-node)
                     (z/append-child target-zloc new-node))
          new-content (z/root-string updated)]
      {:old_text old-text
       :new_text new-content
       :base-content content
       :new-content new-content})))

(defn strip-bom
  "Strip UTF-8 BOM if present. Returns [bom text]."
  [content]
  (if (.startsWith content "\uFEFF")
    ["\uFEFF" (subs content 1)]
    ["" content]))

(defn detect-line-ending
  "Detect the dominant line ending: \\r\\n or \\n."
  [content]
  (let [crlf-idx (.indexOf content "\r\n")
        lf-idx   (.indexOf content "\n")]
    (cond
      (= lf-idx -1) "\n"
      (= crlf-idx -1) "\n"
      (< crlf-idx lf-idx) "\r\n"
      :else "\n")))

(defn normalize-to-lf [text]
  (-> text
      (str/replace #"\r\n" "\n")
      (str/replace #"\r" "\n")))

(defn restore-line-endings [text ending]
  (if (= ending "\r\n")
    (str/replace text #"\n" "\r\n")
    text))

(defn normalize-for-fuzzy
  "Normalize text for fuzzy matching. Handles:
   - Smart single quotes → '
   - Smart double quotes → \"
   - Unicode dashes/hyphens → -
   - Special Unicode spaces → regular space
   - Trailing whitespace per line
   - Consecutive horizontal whitespace collapsed
   - Consecutive periods collapsed"
  [text]
  (-> text
      ;; Strip trailing whitespace per line
      (str/split #"\n")
      (->> (map #(str/replace % #"\s+$" ""))
           (str/join "\n"))
      ;; Smart single quotes → '
      (str/replace #"[\u2018\u2019\u201A\u201B]" "'")
      ;; Smart double quotes → "
      (str/replace #"[\u201C\u201D\u201E\u201F]" "\"")
      ;; Unicode dashes/hyphens → -
      (str/replace #"[\u2010\u2011\u2012\u2013\u2014\u2015\u2212]" "-")
      ;; Special spaces → regular space
      (str/replace #"[\u00A0\u2002-\u200A\u202F\u205F\u3000]" " ")
      ;; Collapse consecutive horizontal whitespace (not newlines)
      (str/replace #"[^\S\n]+" " ")
      ;; Collapse consecutive periods
      (str/replace #"\.{2,}" ".")))

;; ============================================================
;; Core edit engine (matches pi's edit semantics)
;; ============================================================

(defn normalize-char
  "Normalize a single character for fuzzy comparison."
  [c]
  (cond
    ;; Smart single quotes → '
    (#{\u2018 \u2019 \u201A \u201B} c) \'
    ;; Smart double quotes → "
    (#{\u201C \u201D \u201E \u201F} c) \"
    ;; Unicode dashes/hyphens → -
    (#{\u2010 \u2011 \u2012 \u2013 \u2014 \u2015 \u2212} c) \-
    ;; Special spaces → regular space
    (#{\u00A0 \u2002 \u2003 \u2004 \u2005 \u2006 \u2007 \u2008 \u2009 \u200A \u202F \u205F \u3000} c) \space
    ;; Newline — keep
    (or (= c \newline) (= c \return)) c
    ;; Regular char
    :else c))

(defn map-norm-pos-to-orig
  "Map a position in normalized content back to the corresponding position
   in original content. Handles non-length-preserving normalizations
   (horizontal whitespace collapsing, period collapsing).
   Returns orig-position in original content."
  [original normalized target-norm-pos]
  (loop [oi 0
         ni 0]
    (if (or (>= ni target-norm-pos) (>= oi (count original)))
      oi
      (let [oc (nth original oi)
            nc (nth normalized ni nil)]
        (if (nil? nc)
          oi
          (let [norm-oc (normalize-char oc)]
            (cond
              ;; Char skipped in normalization (like \r that gets consumed)
              (nil? norm-oc)
              (recur (inc oi) ni)

              ;; Both are spaces: check if this is a collapse (extra orig space)
              (and (= norm-oc \space) (= nc \space)
                   (< (inc oi) (count original))
                   (= (normalize-char (nth original (inc oi))) \space))
              (recur (inc oi) ni)

              ;; Both are periods: check if this is a collapse (extra orig period)
              (and (= norm-oc \.) (= nc \.)
                   (< (inc oi) (count original))
                   (= (normalize-char (nth original (inc oi))) \.))
              (recur (inc oi) ni)

              ;; Normal matching chars
              :else
              (recur (inc oi) (inc ni)))))))))

(defn fuzzy-find
  "Find old-text in content. Tries exact match first, then fuzzy.
   Returns {:found :index :match-length :used-fuzzy :content-for-replacement}
   or {:found false}."
  [content old-text]
  ;; Try exact match first
  (let [idx (.indexOf content old-text)]
    (if (not= idx -1)
      {:found true :index idx :match-length (count old-text) :used-fuzzy false
       :content-for-replacement content}
      ;; Try fuzzy match
      (let [fuzzy-content (normalize-for-fuzzy content)
            fuzzy-old     (normalize-for-fuzzy old-text)
            fuzzy-idx     (.indexOf fuzzy-content fuzzy-old)]
        (if (not= fuzzy-idx -1)
          (let [fuzzy-old-len (count fuzzy-old)
                orig-start    (map-norm-pos-to-orig content fuzzy-content fuzzy-idx)
                orig-end      (map-norm-pos-to-orig content fuzzy-content (+ fuzzy-idx fuzzy-old-len))
                orig-match-len (- orig-end orig-start)]
            {:found true
             :index orig-start
             :match-length orig-match-len
             :used-fuzzy true
             :content-for-replacement content})
          {:found false})))))

(defn count-occurrences
  "Count how many times old-text appears in content (fuzzy-aware)."
  [content old-text]
  (let [fc (normalize-for-fuzzy content)
        fo (normalize-for-fuzzy old-text)]
    (loop [idx 0 cnt 0]
      (let [found (.indexOf fc fo idx)]
        (if (= found -1)
          cnt
          (recur (+ found (count fo)) (inc cnt)))))))

(defn- offset->line
  "Convert a 0-based char offset in LF-normalized text to a 1-based line number."
  [^String s offset]
  (let [limit (min (max 0 offset) (count s))]
    (loop [i 0 ln 1]
      (if (>= i limit)
        ln
        (recur (inc i) (if (= \newline (.charAt s i)) (inc ln) ln))))))

(defn- occurrence-lines
  "Return 1-based line numbers for each fuzzy-normalized occurrence of old-text in content."
  [content old-text]
  (let [fc (normalize-for-fuzzy content)
        fo (normalize-for-fuzzy old-text)]
    (if (empty? fo)
      []
      (loop [idx 0 acc []]
        (let [found (.indexOf fc fo idx)]
          (if (= found -1)
            acc
            (recur (+ found (count fo)) (conj acc (offset->line fc found)))))))))

(defn- norm-cmp-line [s]
  (-> (str/trim (or s ""))
      (str/replace #"\s+" " ")))

(defn- tokenize-line [s]
  (->> (str/split (or s "") #"[\s()\[\]{}]+")
       (remove str/blank?)
       set))

(defn- jaccard [a b]
  (let [u (count (into a b))]
    (if (zero? u)
      0.0
      (/ (double (count (filter b a))) (double u)))))

(defn- trunc-line [s]
  (let [t (or s "")]
    (if (> (count t) 120) (str (subs t 0 120) "...") t)))

(defn- find-anchor-line
  "Find 0-based line index in file-lines matching anchor (exact trimmed match first, else Jaccard >= 0.5)."
  [file-lines anchor]
  (let [exact (first (keep-indexed (fn [idx fl]
                                     (when (= (str/trim fl) anchor) idx))
                                   file-lines))]
    (if (some? exact)
      exact
      (let [atoks (tokenize-line anchor)]
        (when (seq atoks)
          (let [best (reduce (fn [acc [idx fl]]
                               (let [score (jaccard atoks (tokenize-line fl))]
                                 (if (and (>= score 0.5) (> score (:score acc)))
                                   {:idx idx :score score}
                                   acc)))
                             {:idx nil :score 0.0}
                             (map-indexed vector file-lines))]
            (:idx best)))))))

(defn- closest-match-hint
  "Produce an actionable hint pointing to the closest matching region in content."
  [content old-text]
  (let [old-lines  (str/split old-text #"\n" -1)
        file-lines (str/split content #"\n" -1)
        anchor-idx (first (keep-indexed (fn [i l] (when-not (str/blank? l) i)) old-lines))]
    (when (some? anchor-idx)
      (let [anchor (str/trim (nth old-lines anchor-idx))
            hit    (find-anchor-line file-lines anchor)]
        (when (some? hit)
          (let [start-idx (max 0 (- hit anchor-idx))
                diff-idx  (first (keep-indexed
                                  (fn [k ol]
                                    (let [fi (+ start-idx k)
                                          fl (when (< fi (count file-lines)) (nth file-lines fi))]
                                      (when (or (nil? fl)
                                                (not= (norm-cmp-line ol) (norm-cmp-line fl)))
                                        {:k k :fi fi :expected ol :actual (or fl "<EOF>")})))
                                  old-lines))]
            (if diff-idx
              (str "\n  closest match starts at line " (inc start-idx)
                   "; first difference at line " (inc (:fi diff-idx)) ":\n"
                   "    expected: " (trunc-line (:expected diff-idx)) "\n"
                   "    actual:   " (trunc-line (:actual diff-idx)))
              (str "\n  closest match at line " (inc start-idx)
                   " differs only in whitespace/line endings"))))))))

(defn- already-applied-line
  "If new-text is non-empty and occurs exactly once (fuzzy-aware) in content, return its 1-based line number."
  [content new-text]
  (when-not (empty? new-text)
    (let [lines (occurrence-lines content new-text)]
      (when (= 1 (count lines))
        (first lines)))))

(defn apply-edits-pi-style
  "Apply edits matching pi's semantics:
   - All edits matched against the SAME original content
   - Each oldText must be unique (unless :replace-all is true)
   - Edits must not overlap
   - Applied in reverse order by match position (stable offsets)
   - Fuzzy matching maps positions back to original content
   Returns {:base-content :new-content} or {:base-content :new-content :noop true}."
  [content edits & {:keys [replace-all allow-noop]}]
  (when (empty? edits)
    (throw (ex-info "No edits provided" {})))

  ;; Check for empty oldText
  (doseq [[i edit] (map-indexed vector edits)]
    (when (empty? (:old edit))
      (throw (ex-info (str "edits[" i "].oldText must not be empty") {}))))

  ;; Find all matches against original content
  (let [base-content content
        matched-edits
        (loop [i 0 result []]
          (if (= i (count edits))
            result
            (let [edit  (edits i)
                  match (fuzzy-find base-content (:old edit))]
              (if-not (:found match)
                (let [applied-ln (already-applied-line base-content (:new edit))]
                  (if (and allow-noop applied-ln)
                    (do
                      (binding [*out* *err*]
                        (println (str "NOTE: edits[" i "] already applied, skipped")))
                      (recur (inc i) result))
                    (let [hint-applied (when applied-ln
                                         (str "\n  hint: edits[" i "] appears to be already applied "
                                              "(new text found at line " applied-ln "). "
                                              "Use --allow-noop to treat as success."))
                          hint-closest (when-not applied-ln
                                         (closest-match-hint base-content (:old edit)))]
                      (throw (ex-info (str "Could not find the exact text in file. "
                                           "oldText must match exactly including all whitespace and newlines.\n"
                                           "  edits[" i "]: " (pr-str (subs (:old edit) 0 (min 80 (count (:old edit)))))
                                           hint-applied
                                           hint-closest)
                                      {:edit-index i})))))
                (let [occurrences (count-occurrences base-content (:old edit))]
                  (when (and (> occurrences 1) (not replace-all))
                    (let [lines (occurrence-lines base-content (:old edit))]
                      (throw (ex-info (str "Found " occurrences " occurrences of edits[" i "] in file. "
                                           "Each oldText must be unique (or use --replace-all).\n"
                                           "  occurrences at lines: " (str/join ", " lines))
                                      {:edit-index i :occurrences occurrences :lines lines}))))
                  (when (:used-fuzzy match)
                    (binding [*out* *err*]
                      (println (str "NOTE: fuzzy match used for edits[" i "] at line "
                                    (offset->line base-content (:index match))))))
                  (recur (inc i)
                         (conj result {:edit-index    i
                                       :match-index   (:index match)
                                       :match-length  (:match-length match)
                                       :new-text      (:new edit)})))))))]

    (if (empty? matched-edits)
      {:base-content base-content
       :new-content  base-content
       :noop         true}
      (let [sorted (vec (sort-by :match-index matched-edits))]
        ;; Check for overlaps
        (doseq [i (range 1 (count sorted))]
          (let [prev (sorted (dec i))
                curr (sorted i)]
            (when (> (+ (:match-index prev) (:match-length prev)) (:match-index curr))
              (throw (ex-info (str "edits[" (:edit-index prev) "] and edits[" (:edit-index curr)
                                   "] overlap. Merge them into one edit or target disjoint regions.")
                              {})))))

        ;; Apply in reverse order (stable offsets)
        (let [new-content
              (reduce
               (fn [text edit]
                 (str (subs text 0 (:match-index edit))
                      (:new-text edit)
                      (subs text (+ (:match-index edit) (:match-length edit)))))
               base-content
               (reverse sorted))]

          (if (= base-content new-content)
            (if allow-noop
              {:base-content base-content
               :new-content  base-content
               :noop         true}
              (throw (ex-info "No changes made. The replacement produced identical content." {})))
            {:base-content base-content
             :new-content  new-content}))))))

(defn replace-all
  "Replace ALL occurrences of each old->new mapping.
   Unlike apply-edits-pi-style, this does global string replacement
   (not position-based). Skips uniqueness check entirely.
   Useful for batch refactoring (e.g. color constants)."
  [content edits]
  (let [result (reduce (fn [txt {:keys [old new]}]
                         (str/replace txt old new))
                       content
                       edits)]
    (if (= content result)
      (throw (ex-info "No changes made." {}))
      {:base-content content
       :new-content  result})))

;; ============================================================
;; --edit spec parsing (strict ambiguity check)
;; ============================================================

(defn- count-non-overlapping
  "Count non-overlapping occurrences of sub in s."
  [^String s ^String sub]
  (let [sub-len (count sub)]
    (loop [from 0 cnt 0]
      (let [idx (.indexOf s sub from)]
        (if (neg? idx)
          cnt
          (recur (+ idx sub-len) (inc cnt)))))))

(defn parse-edit-specs [specs sep]
  (if (empty? sep)
    {:error "Separator (--sep) must not be empty."}
    (let [results (map-indexed
                   (fn [i spec]
                     (let [cnt (count-non-overlapping spec sep)]
                       (cond
                         (zero? cnt)
                         {:error (str "Separator '" sep "' not found in edit spec: "
                                      (subs spec 0 (min 60 (count spec))))}

                         (> cnt 1)
                         {:error (str "edit spec #" i " contains " cnt
                                      " occurrences of separator '" sep
                                      "' — ambiguous split (common in Clojure: ->, >=, [:> ...], HTML). "
                                      "Use --sep '|||' (a separator absent from the code) "
                                      "or --edits-file - with SEARCH/REPLACE blocks.")}

                         :else
                         (let [idx (.indexOf ^String spec ^String sep)]
                           {:old (subs spec 0 idx)
                            :new (subs spec (+ idx (count sep)))}))))
                   specs)]
      (if-let [err (first (filter :error results))]
        err
        (vec results)))))

;; ============================================================
;; Bracket culprit attribution, clj-kondo --lint, and --diff
;; ============================================================

(defn- format-bracket-context
  "Extract [at line L, column C] from rewrite-clj error and show lines L-2..L+2."
  [content err-msg]
  (when-let [[_ line-str] (re-find #"\[at line (\d+), column \d+\]" (or err-msg ""))]
    (let [target-ln (parse-long line-str)
          lines     (str/split (normalize-to-lf content) #"\n" -1)
          n         (count lines)
          start-ln  (max 1 (- target-ln 2))
          end-ln    (min n (+ target-ln 2))
          width     (count (str end-ln))]
      (when (<= start-ln end-ln)
        (str "  context:\n"
             (->> (range start-ln (inc end-ln))
                  (map (fn [ln]
                         (let [marker (if (= ln target-ln) ">" " ")
                               lnum   (format (str "%" width "d") ln)
                               text   (nth lines (dec ln) "")]
                           (str "    " marker " " lnum " | " text))))
                  (str/join "\n")))))))

(defn- bracket-culprit-lines
  "Attribute a bracket validation failure back to individual edits when possible.
   Returns vector of indented detail lines (empty when nothing extra to print)."
  [normalized bom line-ending edits final-content err-msg]
  (let [culprits (keep-indexed
                  (fn [i edit]
                    (try
                      (let [res (apply-edits-pi-style normalized [edit])
                            cand (str bom (restore-line-endings (:new-content res) line-ending))
                            vr (validate-code cand)]
                        (when-not (:valid vr)
                          (str "  culprit: edits[" i "] breaks brackets on its own (" (:error vr) ")")))
                      (catch Exception _
                        nil)))
                  edits)
        attr-lines (if (seq culprits)
                     (vec culprits)
                     ["  note: no single edit breaks brackets alone; the combination does"])
        ctx (format-bracket-context final-content err-msg)]
    (cond-> attr-lines
      ctx (conj ctx))))

(defn- ext->kondo-lang [file-path]
  (let [ext (some-> (fs/extension file-path) str/lower-case)]
    (case ext
      ("clj" "bb") "clj"
      "cljs"       "cljs"
      "cljc"       "cljc"
      "edn"        "edn"
      "cljd"       :unsupported
      nil)))

(defn- nearest-existing-dir [file-path]
  (loop [p (fs/parent (fs/absolutize (fs/path file-path)))]
    (cond
      (nil? p) nil
      (fs/directory? p) (str p)
      :else (recur (fs/parent p)))))

(defn- kondo-error-multiset [output]
  (->> (str/split-lines (or output ""))
       (keep (fn [line]
               (when-let [[_ msg] (re-find #":\d+:\d+:\s*error:\s*(.+)$" line)]
                 {:msg msg :raw line})))
       vec))

(defn- kondo-warning-count [output]
  (->> (str/split-lines (or output ""))
       (filter #(re-find #":\d+:\d+:\s*warning:\s*" %))
       count))

(defn- run-kondo [lang filename content cwd]
  (let [args ["clj-kondo" "--lang" lang "--filename" filename "--lint" "-" :in content]]
    (apply sh (if cwd (concat args [:dir cwd]) args))))

(defn- lint-new-errors
  "Run clj-kondo on old and new content, blocking ONLY newly introduced errors.
   Returns {:ok true} or {:ok false :new-count N :lines [...] }."
  [file-path old-content new-content]
  (let [lang (ext->kondo-lang file-path)]
    (cond
      (= lang :unsupported)
      (do (binding [*out* *err*]
            (println (str "NOTE: --lint not supported for ." (fs/extension file-path) ", skipped")))
          {:ok true})

      (nil? lang)
      {:ok true}

      (nil? (fs/which "clj-kondo"))
      (do (binding [*out* *err*]
            (println "NOTE: clj-kondo not found, --lint skipped"))
          {:ok true})

      :else
      (let [cwd      (nearest-existing-dir file-path)
            old-out  (if (str/blank? old-content)
                       ""
                       (let [r (run-kondo lang file-path old-content cwd)]
                         (str (:out r) (:err r))))
            new-r    (run-kondo lang file-path new-content cwd)
            new-out  (str (:out new-r) (:err new-r))
            old-freq (frequencies (map :msg (kondo-error-multiset old-out)))
            new-errs (kondo-error-multiset new-out)
            added    (loop [rem old-freq errs new-errs acc []]
                       (if (empty? errs)
                         acc
                         (let [{:keys [msg raw]} (first errs)
                               c (get rem msg 0)]
                           (if (pos? c)
                             (recur (assoc rem msg (dec c)) (rest errs) acc)
                             (recur rem (rest errs) (conj acc raw))))))
            warns    (kondo-warning-count new-out)]
        (when (and (empty? added) (pos? warns))
          (binding [*out* *err*]
            (println (str "NOTE: clj-kondo: " warns " warning(s)"))))
        (if (seq added)
          {:ok false :new-count (count added) :lines (take 10 added)}
          {:ok true})))))

(defn- print-unified-diff [label old-content new-content]
  (if (nil? (fs/which "diff"))
    (binding [*out* *err*]
      (println "NOTE: diff command not found, --diff skipped"))
    (let [tmp-old (fs/create-temp-file {:prefix ".safe-diff-old-" :suffix ".tmp"})
          tmp-new (fs/create-temp-file {:prefix ".safe-diff-new-" :suffix ".tmp"})]
      (try
        (spit (str tmp-old) old-content)
        (spit (str tmp-new) new-content)
        (let [r (sh "diff" "-u"
                    "--label" (str "a/" label)
                    "--label" (str "b/" label)
                    (str tmp-old) (str tmp-new))]
          (when (and (not (str/blank? (:out r))) (#{0 1} (:exit r)))
            (print (:out r))
            (when-not (str/ends-with? (:out r) "\n")
              (println))
            (flush)))
        (catch java.io.IOException _
          (binding [*out* *err*]
            (println "NOTE: diff command failed, --diff skipped")))
        (finally
          (when (fs/exists? tmp-old) (fs/delete-if-exists tmp-old))
          (when (fs/exists? tmp-new) (fs/delete-if-exists tmp-new)))))))

;; ============================================================
;; --edits-file parsing (EDN vector or raw SEARCH/REPLACE blocks)
;; Supports single-file and multi-file (`=== FILE: <path>` or :file keys)
;; ============================================================

(def ^:private search-marker  "<<<<<<< SEARCH")
(def ^:private divider-marker "=======")
(def ^:private replace-marker ">>>>>>> REPLACE")
(def ^:private file-header-re #"^=== FILE:\s+(.+?)\s*$")

(defn- group-edits-by-file
  "Merge edits for repeated file paths while preserving first-seen order."
  [entries]
  (loop [es entries order [] groups {}]
    (if (empty? es)
      (mapv (fn [p] {:file p :edits (get groups p)}) order)
      (let [{:keys [file edit]} (first es)]
        (if (contains? groups file)
          (recur (rest es) order (update groups file conj edit))
          (recur (rest es) (conj order file) (assoc groups file [edit])))))))

(defn parse-search-replace-blocks
  "Parse raw SEARCH/REPLACE blocks (zero shell/EDN escaping required).
   Supports optional `=== FILE: <path>` headers for multi-file atomic edits.
   Returns {:multi? false :edits [...]}, {:multi? true :files [{:file :edits} ...]},
   or {:error msg}."
  [raw]
  (let [text  (normalize-to-lf raw)
        lines (str/split text #"\n" -1)
        lines (if (and (seq lines) (= "" (peek lines)))
                (pop lines)
                lines)]
    (loop [i        0
           state    :outside
           start    0
           cur-file nil
           multi?   false
           old-ls   []
           new-ls   []
           entries  []]
      (if (>= i (count lines))
        (cond
          (= state :in-search)
          {:error (str "Unclosed SEARCH block starting at line " start
                       " (missing '" divider-marker "' and '" replace-marker "').")}

          (= state :in-replace)
          {:error (str "Unclosed REPLACE block starting at line " start
                       " (missing '" replace-marker "').")}

          (empty? entries)
          {:error (str "No SEARCH/REPLACE blocks found. Expected '"
                       search-marker "' ... '" divider-marker "' ... '" replace-marker "'.")}

          multi?
          (if (some #(nil? (:file %)) entries)
            {:error "SEARCH block before first '=== FILE:' header."}
            {:multi? true :files (group-edits-by-file entries)})

          :else
          {:multi? false :edits (mapv :edit entries)})
        (let [line    (nth lines i)
              trimmed (str/trimr line)
              lineno  (inc i)]
          (case state
            :outside
            (if-let [[_ fpath] (re-matches file-header-re trimmed)]
              (recur (inc i) :outside 0 fpath true [] [] entries)
              (cond
                (= trimmed search-marker)
                (if (and multi? (nil? cur-file))
                  {:error (str "SEARCH block before first '=== FILE:' header at line " lineno ".")}
                  (recur (inc i) :in-search lineno cur-file multi? [] [] entries))

                (str/blank? line)
                (recur (inc i) :outside start cur-file multi? old-ls new-ls entries)

                :else
                {:error (str "Unexpected text outside SEARCH/REPLACE block at line " lineno
                             ": " (pr-str (subs line 0 (min 60 (count line)))))}))

            :in-search
            (if (= trimmed divider-marker)
              (if (empty? old-ls)
                {:error (str "Empty SEARCH block starting at line " start ".")}
                (recur (inc i) :in-replace start cur-file multi? old-ls [] entries))
              (recur (inc i) :in-search start cur-file multi? (conj old-ls line) new-ls entries))

            :in-replace
            (if (= trimmed replace-marker)
              (let [edit {:old (str/join "\n" old-ls)
                          :new (str/join "\n" new-ls)}]
                (if (and (not multi?) (some? cur-file))
                  {:error (str "SEARCH block before first '=== FILE:' header at line " start ".")}
                  (recur (inc i) :outside 0 cur-file multi? [] []
                         (conj entries {:file cur-file :edit edit}))))
              (recur (inc i) :in-replace start cur-file multi? old-ls (conj new-ls line) entries))))))))

(defn- parse-edn-edits [edn-str source-label]
  (try
    (let [parsed (edn/read-string edn-str)]
      (if-not (and (vector? parsed)
                   (every? #(and (map? %) (contains? % :old) (contains? % :new)) parsed))
        {:error (str source-label " must be an EDN vector of {:old :new} maps")}
        (let [with-file (count (filter #(contains? % :file) parsed))
              total     (count parsed)]
          (cond
            (and (pos? with-file) (< with-file total))
            {:error (str source-label " mixes entries with and without :file key; include :file on all entries or none.")}

            (and (pos? total) (= with-file total))
            {:multi? true
             :files  (group-edits-by-file
                      (mapv (fn [m] {:file (:file m)
                                     :edit (select-keys m [:old :new])})
                            parsed))}

            :else
            {:multi? false :edits parsed}))))
    (catch Exception e
      {:error (str "failed to parse " source-label " EDN: " (.getMessage e))})))

(defn parse-edits-file-content
  "Auto-detect EDN vector (starts with '[') vs SEARCH/REPLACE blocks."
  [raw]
  (let [trimmed (str/triml raw)]
    (if (str/starts-with? trimmed "[")
      (parse-edn-edits raw "--edits-file")
      (parse-search-replace-blocks raw))))

;; ============================================================
;; Multi-file atomic transaction
;; ============================================================

(defn- atomic-write-string! [file-path content]
  (let [target (fs/absolutize (fs/path file-path))
        parent (fs/parent target)
        ext    (let [e (fs/extension target)]
                 (if (str/blank? e) ".tmp" (str "." e)))
        tmp    (fs/create-temp-file {:dir parent :prefix ".safe-edit-" :suffix ext})]
    (try
      (spit (str tmp) content)
      (fs/move tmp target {:replace-existing true :atomic-move true})
      (finally
        (when (fs/exists? tmp)
          (fs/delete-if-exists tmp))))))

(defn- fail-multi! [file-path msg & [extra-lines]]
  (let [lines (str/split-lines (str msg))]
    (println (str "ERROR: [" file-path "] " (first lines)))
    (doseq [l (rest lines)]
      (println l))
    (doseq [l extra-lines]
      (println l))
    (println "  No files modified.")
    (System/exit 1)))

(defn- run-multi-file! [files opts]
  (when (:file opts)
    (println "ERROR: do not combine --file with === FILE: headers")
    (System/exit 1))
  (when (or (:target opts) (:mapping-file opts) (:unwrap-symbol opts))
    (println "ERROR: multi-file mode cannot be combined with --target, --mapping-file, or --unwrap-symbol")
    (System/exit 1))
  (when (empty? files)
    (println "ERROR: no files specified in multi-file edits")
    (System/exit 1))

  ;; Phase 1: validate every file completely in memory
  (let [prepared
        (mapv (fn [{:keys [file edits]}]
                (when-not (fs/exists? file)
                  (fail-multi! file (str "File not found: " file)))
                (let [orig-bytes    (fs/read-all-bytes file)
                      raw           (slurp file)
                      [bom content] (strip-bom raw)
                      line-ending   (detect-line-ending content)
                      normalized    (normalize-to-lf content)
                      result        (try
                                      (if (:replace-all opts)
                                        (replace-all normalized edits)
                                        (apply-edits-pi-style normalized edits :allow-noop (:allow-noop opts)))
                                      (catch Exception e
                                        (fail-multi! file (.getMessage e))))
                      final-content (str bom (restore-line-endings (:new-content result) line-ending))]
                  (if (:noop result)
                    {:file file :noop true :edits edits :orig raw :final raw :orig-bytes orig-bytes}
                    (let [vr (validate-code final-content)]
                      (when-not (:valid vr)
                        (let [details (when-not (:replace-all opts)
                                        (bracket-culprit-lines normalized bom line-ending edits final-content (:error vr)))]
                          (fail-multi! file
                                       (str "edits would break brackets in " file "\n  " (:error vr))
                                       details)))
                      (when (:lint opts)
                        (let [lr (lint-new-errors file raw final-content)]
                          (when-not (:ok lr)
                            (println (str "ERROR: clj-kondo reported " (:new-count lr) " new error(s) in " file))
                            (doseq [l (:lines lr)]
                              (println (str "  " l)))
                            (println "  No files modified.")
                            (System/exit 1))))
                      {:file file :noop false :edits edits :orig raw :final final-content :orig-bytes orig-bytes}))))
              files)
        to-write (remove :noop prepared)]

    (if (:dry-run opts)
      (do
        (doseq [{:keys [file noop edits orig final]} prepared]
          (if noop
            (println (str "OK: " file " unchanged (edits already applied)"))
            (do
              (println (str "OK: " file " would be updated (" (count edits) " edit(s))"))
              (when (:diff opts)
                (print-unified-diff file orig final)))))
        (System/exit 0))

      ;; Phase 2: atomic write with rollback on any error
      (let [written (atom [])]
        (try
          (doseq [{:keys [file final orig-bytes] :as entry} to-write]
            (atomic-write-string! file final)
            (swap! written conj entry))
          (catch Exception e
            (let [n (count @written)]
              (doseq [{:keys [file orig-bytes]} (reverse @written)]
                (try
                  (let [target (fs/absolutize (fs/path file))
                        parent (fs/parent target)
                        tmp    (fs/create-temp-file {:dir parent :prefix ".safe-edit-rb-" :suffix ".tmp"})]
                    (fs/write-bytes tmp orig-bytes)
                    (fs/move tmp target {:replace-existing true :atomic-move true}))
                  (catch Exception _ nil)))
              (println (str "ERROR: write failed for " (or (.getMessage e) "unknown error")
                            "; rolled back " n " file(s)"))
              (System/exit 1))))

        (when (:format opts)
          (doseq [{:keys [file]} to-write]
            (sh "clojure-lsp" "format" "--filenames" file)))

        (doseq [{:keys [file noop edits orig final]} prepared]
          (if noop
            (println (str "OK: " file " unchanged (edits already applied)"))
            (do
              (println (str "OK: " file " updated (" (count edits) " edit(s))"
                            (when (:format opts) ", formatted")))
              (when (:diff opts)
                (print-unified-diff file orig final)))))
        (System/exit 0)))))

;; ============================================================
;; Arg parsing
;; ============================================================

(defn parse-args [args]
  (loop [args    args
         opts    {}
         edits   []
         unknown []]
    (if (empty? args)
      (assoc opts :edit-specs edits :unknown unknown)
      (let [[k & rst] args]
        (cond
          (= k "--file")          (recur (rest rst) (assoc opts :file (first rst)) edits unknown)
          (= k "--old")           (recur (rest rst) (assoc opts :old (first rst)) edits unknown)
          (= k "--new")           (recur (rest rst) (assoc opts :new (first rst)) edits unknown)
          (= k "--edit")          (recur (rest rst) opts (conj edits (first rst)) unknown)
          (= k "--edits")         (recur (rest rst) (assoc opts :edits-str (first rst)) edits unknown)
          (= k "--edits-file")    (recur (rest rst) (assoc opts :edits-file (first rst)) edits unknown)
          (= k "--sep")           (recur (rest rst) (assoc opts :sep (first rst)) edits unknown)
          (= k "--dry-run")       (recur rst (assoc opts :dry-run true) edits unknown)
          (= k "--format")        (recur rst (assoc opts :format true) edits unknown)
          (= k "--target")        (recur (rest rst) (assoc opts :target (first rst)) edits unknown)
          (= k "--op")            (recur (rest rst) (assoc opts :op (keyword (first rst))) edits unknown)
          (= k "--swap")          (recur (rest rst) (assoc opts :swap (first rst)) edits unknown)
          (= k "--idx")           (recur (rest rst) (assoc opts :idx (first rst)) edits unknown)
          (= k "--wrap")          (recur (rest rst) (assoc opts :wrap (first rst)) edits unknown)
          (= k "--replace-all")   (recur rst (assoc opts :replace-all true) edits unknown)
          (= k "--allow-noop")    (recur rst (assoc opts :allow-noop true) edits unknown)
          (= k "--lint")          (recur rst (assoc opts :lint true) edits unknown)
          (= k "--diff")          (recur rst (assoc opts :diff true) edits unknown)
          (= k "--mapping-file")  (recur (rest rst) (assoc opts :mapping-file (first rst)) edits unknown)
          (= k "--unwrap-symbol") (recur (rest rst) (assoc opts :unwrap-symbol (first rst)) edits unknown)
          :else                   (recur rst opts edits (conj unknown k)))))))

;; ============================================================
;; Main
;; ============================================================

(defn- active-edit-sources [opts]
  (cond-> []
    (or (some? (:old opts)) (some? (:new opts))) (conj "--old/--new")
    (seq (:edit-specs opts))                     (conj "--edit")
    (some? (:edits-str opts))                    (conj "--edits")
    (some? (:edits-file opts))                   (conj "--edits-file")))

(defn -main [& args]
  (let [opts (parse-args args)]

    ;; Reject unknown arguments immediately
    (when (seq (:unknown opts))
      (println (str "ERROR: unknown argument: " (first (:unknown opts))))
      (System/exit 1))

    ;; Validate --op value when provided
    (when (and (some? (:op opts))
               (not (#{:swap :remove :insert :splice :wrap :replace} (:op opts))))
      (println (str "ERROR: unknown --op: " (name (:op opts))))
      (System/exit 1))

    ;; Reject conflicting edit sources (skip when using --target, which uses --new)
    (when-not (:target opts)
      (let [sources (active-edit-sources opts)]
        (when (> (count sources) 1)
          (println (str "ERROR: use only one edit source (got: " (str/join ", " sources) ")"))
          (System/exit 1))))

    ;; Pre-read --edits-file once so we can detect multi-file mode before requiring --file
    (let [ef-parsed (when (:edits-file opts)
                      (let [ef (:edits-file opts)
                            raw (if (= ef "-")
                                  (slurp *in*)
                                  (if (fs/exists? ef)
                                    (slurp ef)
                                    (do (println (str "ERROR: edits file not found: " ef))
                                        (System/exit 1))))
                            result (parse-edits-file-content raw)]
                        (when (:error result)
                          (println (str "ERROR: " (:error result)))
                          (System/exit 1))
                        result))]

      (when (:multi? ef-parsed)
        (run-multi-file! (:files ef-parsed) opts))

      ;; Single-file mode: require --file
      (when-not (:file opts)
        (println "ERROR: --file is required") (System/exit 1))
      (when-not (fs/exists? (:file opts))
        (println (str "ERROR: File not found: " (:file opts))) (System/exit 1))

      ;; Build edit list
      (let [edits (cond
                    ef-parsed
                    (:edits ef-parsed)

                    (:edits-str opts)
                    (try
                      (let [parsed (read-string (:edits-str opts))]
                        (if (and (vector? parsed) (every? #(and (map? %) (contains? % :old)) parsed))
                          parsed
                          (do (println "ERROR: --edits must be an EDN vector of {:old :new} maps")
                              (System/exit 1))))
                      (catch Exception e
                        (println (str "ERROR: failed to parse --edits EDN: " (.getMessage e)))
                        (System/exit 1)))

                  (seq (:edit-specs opts))
                  (let [sep    (or (:sep opts) ">")
                        result (parse-edit-specs (:edit-specs opts) sep)]
                    (if (and (map? result) (:error result))
                      (do (println (str "ERROR: " (:error result)))
                          (System/exit 1))
                      result))

                  (and (:old opts) (some? (:new opts)))
                  [{:old (:old opts) :new (:new opts)}]

                  (:target opts)
                  nil  ; handled below, not text-based

                  (:mapping-file opts)
                  []  ; handled below, reads from file

                  (:unwrap-symbol opts)
                  []  ; handled below

                  :else
                  (do (println "ERROR: provide --old/--new, --edit, --edits, --edits-file, or --target")
                      (System/exit 1)))

          target  (:target opts)
          file    (:file opts)
          raw     (slurp file)

          ;; Normalize: strip BOM, detect line ending, normalize to LF
          [bom content] (strip-bom raw)
          line-ending   (detect-line-ending content)
          normalized    (normalize-to-lf content)]

      ;; Apply edits (pi-style: all against original, reverse order)
      ;; OR target-based (AST replacement by position)
      (try
        (if target
          (let [op        (:op opts)
                new-text  (:new opts)
                swap-idxs (when (:swap opts) (map parse-long (str/split (:swap opts) #",")))
                idx       (when (:idx opts) (parse-long (:idx opts)))

                result
                (case op
                  :swap (swap-children normalized target (first swap-idxs) (second swap-idxs))
                  :remove (remove-child normalized target idx)
                  :insert (insert-child normalized target idx new-text)
                  :splice (splice-form normalized target)
                  :wrap (wrap-form normalized target new-text)
                  ;; default: replace entire form
                  (replace-by-target normalized target new-text))

                new-content (:new-content result)
                final-content (str bom (restore-line-endings new-content line-ending))]
            (let [vr (validate-code final-content)]
              (if (:valid vr)
                (if (:dry-run opts)
                  (do (println (str "OK: target " target " would replace " (count (:old_text result)) " chars"))
                      (System/exit 0))
                  (do (spit file final-content)
                      (when (:format opts)
                        (let [fmt-result (sh "clojure-lsp" "format" "--filenames" file)]
                          (if (zero? (:exit fmt-result))
                            (println (str "OK: " file " updated (target " target ", formatted)"))
                            (println (str "OK: " file " updated (target " target ", format failed: " (str/trim (:err fmt-result)) ")")))))
                      (when-not (:format opts)
                        (println (str "OK: " file " updated (target " target ", replaced " (count (:old_text result)) " chars)")))
                      (System/exit 0)))
                (do (println (str "ERROR: target edit would break brackets in " file))
                    (println (str "  " (:error vr)))
                    (println "  File NOT modified.")
                    (System/exit 1))))))

          ;; ─── Text-based edit ───
          (let [result (cond
                        (:mapping-file opts)
                        (let [map-path (:mapping-file opts)
                              lines (str/split-lines (slurp map-path))
                              map-edits (mapv (fn [line]
                                               (let [[_ old new] (re-matches #"([^|]+)\|\|([^|]+)" line)]
                                                 (when (and old new) {:old old :new new})))
                                              lines)
                              valid (remove nil? map-edits)]
                          (if (empty? valid)
                            (do (println "ERROR: no valid mappings found in " map-path)
                                (System/exit 1))
                            (replace-all normalized valid)))

                        (:replace-all opts)
                        (replace-all normalized edits)

                        (:unwrap-symbol opts)
                        (unwrap-by-symbol normalized (:unwrap-symbol opts))

                        :else
                        (apply-edits-pi-style normalized edits :allow-noop (:allow-noop opts)))
                new-content (:new-content result)
                final-content (str bom (restore-line-endings new-content line-ending))]

          (when (:noop result)
            (println (str "OK: " file " unchanged (edits already applied)"))
            (System/exit 0))

          ;; Validate with rewrite-clj
          (let [vr (validate-code final-content)]
            (if (:valid vr)
              (do
                (when (:lint opts)
                  (let [lr (lint-new-errors file raw final-content)]
                    (when-not (:ok lr)
                      (println (str "ERROR: clj-kondo reported " (:new-count lr) " new error(s) in " file))
                      (doseq [l (:lines lr)]
                        (println (str "  " l)))
                      (println "  File NOT modified.")
                      (System/exit 1))))
                (if (:dry-run opts)
                  (do (println (str "OK: " (count edits) " edit(s) would produce valid Clojure"))
                      (when (:diff opts)
                        (print-unified-diff file raw final-content))
                      (System/exit 0))
                  (do (spit file final-content)
                      (when (:format opts)
                        (let [fmt-result (sh "clojure-lsp" "format" "--filenames" file)]
                          (if (zero? (:exit fmt-result))
                            (println (str "OK: " file " updated" (when (:mapping-file opts) (str " (mapping: " (:mapping-file opts) ")")) (when (and (not (:mapping-file opts)) (seq edits)) (str " (" (count edits) " edit(s))")) ", formatted)"))
                            (println (str "OK: " file " updated" (when (:mapping-file opts) (str " (mapping: " (:mapping-file opts) ")")) (when (and (not (:mapping-file opts)) (seq edits)) (str " (" (count edits) " edit(s))")) ", format failed: " (str/trim (:err fmt-result)) ")")))))
                      (when-not (:format opts)
                        (println (str "OK: " file " updated" (when (:mapping-file opts) (str " (mapping: " (:mapping-file opts) ")")) (when (and (not (:mapping-file opts)) (seq edits)) (str " (" (count edits) " edit(s))")))))
                      (when (:diff opts)
                        (print-unified-diff file raw final-content))
                      (System/exit 0))))
              (do (println (str "ERROR: edits would break brackets in " file))
                  (println (str "  " (:error vr)))
                  (when (and (not (:mapping-file opts))
                             (not (:replace-all opts))
                             (not (:unwrap-symbol opts)))
                    (doseq [l (bracket-culprit-lines normalized bom line-ending edits final-content (:error vr))]
                      (println l)))
                  (println "  File NOT modified.")
                  (System/exit 1)))))

        (catch Exception e
          (println (str "ERROR: " (.getMessage e)))
          (println "  File NOT modified.")
          (System/exit 1)))))))

(apply -main *command-line-args*)
