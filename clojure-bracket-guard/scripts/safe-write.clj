#!/usr/bin/env bb
;; Atomic validate-then-write for Clojure-family files (.clj/.cljs/.cljc/.cljd/.edn/.bb).
;;
;; Reads content from stdin by default (or --content-file <path|->), validates
;; balanced brackets via rewrite-clj, and ONLY writes atomically when valid.
;;
;; Usage:
;;   bb safe-write.clj --file src/core.clj <<'EOF'
;;   (ns core)
;;   (defn hello [x] (str "hi " x))
;;   EOF
;;
;;   bb safe-write.clj --file src/core.clj --content-file /tmp/draft.clj
;;
;; Options:
;;   --file <path>          Target Clojure file (required)
;;   --content-file <p|->   Read content from file path or "-" for stdin (default: stdin)
;;   --dry-run              Validate only, do not write
;;   --format               Run clojure-lsp format after writing
;;   --no-mkdir             Do not create missing parent directories
;;   --allow-empty          Allow writing blank/empty content
;;   --lint                 Run clj-kondo; block only newly introduced errors
;;   --diff                 Print unified diff after OK line (works with --dry-run)

(ns ^{:clj-kondo/ignore [:namespace-name-mismatch]} safe-write
  (:require [rewrite-clj.parser :as p]
            [clojure.string :as str]
            [babashka.fs :as fs]
            [clojure.java.shell :refer [sh]]))

(defn validate-code [code]
  (if (str/blank? code)
    {:valid true}
    (try
      (p/parse-string-all code)
      {:valid true}
      (catch Exception e
        {:valid false
         :error (.getMessage e)}))))

(defn parse-args [args]
  (loop [args    args
         opts    {}
         unknown []]
    (if (empty? args)
      (assoc opts :unknown unknown)
      (let [[k & rst] args]
        (cond
          (= k "--file")         (recur (rest rst) (assoc opts :file (first rst)) unknown)
          (= k "--content-file") (recur (rest rst) (assoc opts :content-file (first rst)) unknown)
          (= k "--dry-run")      (recur rst (assoc opts :dry-run true) unknown)
          (= k "--format")       (recur rst (assoc opts :format true) unknown)
          (= k "--no-mkdir")     (recur rst (assoc opts :no-mkdir true) unknown)
          (= k "--allow-empty")  (recur rst (assoc opts :allow-empty true) unknown)
          (= k "--lint")         (recur rst (assoc opts :lint true) unknown)
          (= k "--diff")         (recur rst (assoc opts :diff true) unknown)
          :else                  (recur rst opts (conj unknown k)))))))

(defn- count-lines [s]
  (if (empty? s)
    0
    (let [n (count (str/split s #"\n" -1))]
      (if (str/ends-with? s "\n") (dec n) n))))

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

(defn- lint-new-errors [file-path old-content new-content]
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

(defn- atomic-write! [target-path content allow-mkdir?]
  (let [target (fs/absolutize (fs/path target-path))
        parent (fs/parent target)
        ext    (let [e (fs/extension target)]
                 (if (str/blank? e) ".tmp" (str "." e)))]
    (when (and parent (not (fs/exists? parent)))
      (if allow-mkdir?
        (fs/create-dirs parent)
        (throw (ex-info (str "Parent directory does not exist: " parent) {}))))
    (let [tmp (fs/create-temp-file {:dir parent :prefix ".safe-write-" :suffix ext})]
      (try
        (spit (str tmp) content)
        (fs/move tmp target {:replace-existing true :atomic-move true})
        (finally
          (when (fs/exists? tmp)
            (fs/delete-if-exists tmp)))))))

(defn -main [& args]
  (let [opts (parse-args args)]
    (when (seq (:unknown opts))
      (println (str "ERROR: unknown argument: " (first (:unknown opts))))
      (System/exit 1))

    (let [file (:file opts)]
      (when-not file
        (println "ERROR: --file is required")
        (System/exit 1))

      (let [content (cond
                      (or (nil? (:content-file opts))
                          (= "-" (:content-file opts)))
                      (slurp *in*)

                      (fs/exists? (:content-file opts))
                      (slurp (:content-file opts))

                      :else
                      (do (println (str "ERROR: content file not found: " (:content-file opts)))
                          (System/exit 1)))]

        (when (and (str/blank? content) (not (:allow-empty opts)))
          (println (str "ERROR: refusing to write empty/blank content to " file " (pass --allow-empty to override)"))
          (println "  File NOT written.")
          (System/exit 1))

        (let [vr (validate-code content)]
          (when-not (:valid vr)
            (println (str "ERROR: content would break brackets for " file))
            (println (str "  " (:error vr)))
            (println "  File NOT written.")
            (System/exit 1))

          (let [old-content (if (fs/exists? file) (slurp file) "")
                line-count  (count-lines content)
                byte-count  (count (.getBytes ^String content "UTF-8"))]
            (when (:lint opts)
              (let [lr (lint-new-errors file old-content content)]
                (when-not (:ok lr)
                  (println (str "ERROR: clj-kondo reported " (:new-count lr) " new error(s) in " file))
                  (doseq [l (:lines lr)]
                    (println (str "  " l)))
                  (println "  File NOT written.")
                  (System/exit 1))))
            (cond
              (:dry-run opts)
              (do (println (str "OK: " file " would be written (" line-count " lines, " byte-count " bytes)"))
                  (when (:diff opts)
                    (print-unified-diff file old-content content))
                  (System/exit 0))

              (and (fs/exists? file) (= old-content content))
              (do (println (str "OK: " file " unchanged"))
                  (System/exit 0))

              :else
              (try
                (atomic-write! file content (not (:no-mkdir opts)))
                (if (:format opts)
                  (let [fmt-result (sh "clojure-lsp" "format" "--filenames" file)]
                    (if (zero? (:exit fmt-result))
                      (println (str "OK: " file " written (" line-count " lines, " byte-count " bytes), formatted"))
                      (println (str "OK: " file " written (" line-count " lines, " byte-count " bytes), format failed: " (str/trim (:err fmt-result))))))
                  (println (str "OK: " file " written (" line-count " lines, " byte-count " bytes)")))
                (when (:diff opts)
                  (print-unified-diff file old-content content))
                (System/exit 0)
                (catch Exception e
                  (println (str "ERROR: " (.getMessage e)))
                  (println "  File NOT written.")
                  (System/exit 1))))))))))

(apply -main *command-line-args*)
