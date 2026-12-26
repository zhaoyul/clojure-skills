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

(require '[rewrite-clj.parser :as p]
         '[clojure.string :as str]
         '[babashka.fs :as fs]
         '[clojure.java.shell :refer [sh]])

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
          :else                  (recur rst opts (conj unknown k)))))))

(defn- count-lines [s]
  (if (empty? s)
    0
    (let [n (count (str/split s #"\n" -1))]
      (if (str/ends-with? s "\n") (dec n) n))))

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

          (let [line-count (count-lines content)
                byte-count (count (.getBytes ^String content "UTF-8"))]
            (cond
              (:dry-run opts)
              (do (println (str "OK: " file " would be written (" line-count " lines, " byte-count " bytes)"))
                  (System/exit 0))

              (and (fs/exists? file) (= (slurp file) content))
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
                (System/exit 0)
                (catch Exception e
                  (println (str "ERROR: " (.getMessage e)))
                  (println "  File NOT written.")
                  (System/exit 1))))))))))

(apply -main *command-line-args*)
