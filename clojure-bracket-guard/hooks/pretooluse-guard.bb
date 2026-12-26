#!/usr/bin/env bb
;; PreToolUse guard hook for Antigravity and Claude Code.
;;
;; Blocks built-in write/edit tools targeting Clojure-family files
;; (.clj/.cljs/.cljc/.cljd/.edn/.bb) outside staging paths (/scratch/, /tmp/,
;; /private/tmp/, /var/folders/), directing the agent to use safe-edit.clj or
;; safe-write.clj instead.
;;
;; Fail-open on any unexpected input or exception.

(ns ^{:clj-kondo/ignore [:namespace-name-mismatch]} pretooluse-guard
  (:require [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:private clj-ext-re #"\.(?:clj|cljs|cljc|cljd|edn|bb)$")

(defn- staging-path? [path]
  (let [p (str path)]
    (or (str/includes? p "/scratch/")
        (str/starts-with? p "/tmp/")
        (str/starts-with? p "/private/tmp/")
        (str/starts-with? p "/var/folders/"))))

(defn- clj-file? [path]
  (and (string? path)
       (not (str/blank? path))
       (boolean (re-find clj-ext-re (str/lower-case path)))
       (not (staging-path? path))))

(defn- deny-reason [tool-name path]
  (let [is-write? (contains? #{"write_file" "Write"} tool-name)
        action    (if is-write?
                    (str "Use safe-write.clj instead:\n"
                         "bb ~/.agents/skills/clojure-bracket-guard/scripts/safe-write.clj --file '" path "' <<'SAFE_WRITE_EOF'\n"
                         "<content>\n"
                         "SAFE_WRITE_EOF")
                    (str "Use safe-edit.clj instead:\n"
                         "bb ~/.agents/skills/clojure-bracket-guard/scripts/safe-edit.clj --file '" path "' --edits-file - <<'SAFE_EDIT_EOF'\n"
                         "<<<<<<< SEARCH\n<old>\n=======\n<new>\n>>>>>>> REPLACE\n"
                         "SAFE_EDIT_EOF"))]
    (str "Direct " tool-name " on Clojure file '" path "' is blocked by clojure-bracket-guard. "
         "Validate brackets before writing.\n" action)))

(defn- first-non-blank [m ks]
  (some (fn [k]
          (let [v (get m k)]
            (when (and (string? v) (not (str/blank? v))) v)))
        ks))

(defn- handle-antigravity [payload]
  (let [tc   (get payload "toolCall")
        tname (get tc "name")
        args (or (get tc "args") {})
        path (first-non-blank args ["Path" "TargetFile" "AbsolutePath" "file_path"])]
    (if (and (contains? #{"write_file" "edit_file"} tname)
             (clj-file? path))
      (println (json/generate-string {"decision" "deny"
                                      "reason"   (deny-reason tname path)}))
      (println "{}"))))

(defn- handle-claude [payload]
  (let [tname (get payload "tool_name")
        tinput (or (get payload "tool_input") {})
        path (first-non-blank tinput ["file_path"])]
    (when (and (contains? #{"Edit" "MultiEdit" "Write"} tname)
               (clj-file? path))
      (println (json/generate-string
                {"hookSpecificOutput"
                 {"hookEventName"            "PreToolUse"
                  "permissionDecision"       "deny"
                  "permissionDecisionReason" (deny-reason tname path)}})))))

(let [raw (try (slurp *in*) (catch Exception _ ""))]
  (try
    (let [payload (json/parse-string raw)]
      (cond
        (contains? payload "toolCall")
        (handle-antigravity payload)

        (contains? payload "tool_name")
        (handle-claude payload)

        :else
        (println "{}")))
    (catch Exception _
      ;; Fail open on malformed JSON or unexpected structure
      (println "{}"))))
(System/exit 0)
