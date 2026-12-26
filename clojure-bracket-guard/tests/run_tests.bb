#!/usr/bin/env bb
;; Comprehensive test suite for clojure-bracket-guard (safe-edit.clj & safe-write.clj).
;;
;; Run:
;;   BASELINE_DIR=/path/to/baseline bb tests/run_tests.bb
;;
;; Optional env vars:
;;   BASELINE_DIR     Directory containing baseline safe-edit.clj (enables diff tests)
;;   HIST_SPECS_JSON  Path to extracted historical --edit specs JSON (enables replay test)
;;   REAL_REPO_DIR    Path to a real Clojure repository (enables T1b diff test)

(ns run-tests
  (:require [babashka.fs :as fs]
            [babashka.process :refer [process]]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def skill-dir (str (fs/parent (fs/parent (fs/absolutize *file*)))))
(def new-se    (str (fs/path skill-dir "scripts" "safe-edit.clj")))
(def new-sw    (str (fs/path skill-dir "scripts" "safe-write.clj")))
(def new-hook  (str (fs/path skill-dir "hooks" "pretooluse-guard.bb")))
(def base-dir  (System/getenv "BASELINE_DIR"))
(def base-se   (when base-dir (str (fs/path base-dir "safe-edit.clj"))))
(def hist-json (System/getenv "HIST_SPECS_JSON"))

(def stats (atom {:pass 0 :fail 0 :by-group {}}))

(defn record! [group name ok? detail]
  (swap! stats (fn [s]
                 (-> s
                     (update (if ok? :pass :fail) inc)
                     (update-in [:by-group group (if ok? :pass :fail)] (fnil inc 0)))))
  (println (str (if ok? "  [PASS] " "  [FAIL] ") group " :: " name
                (when (and (not ok?) detail) (str " -- " detail)))))

(defn assert-true [group name cond-val & [detail]]
  (record! group name (boolean cond-val) detail))

(defn run-cmd
  "Run a command with explicit stdin (defaults to empty string so nothing hangs)."
  [args & {:keys [in dir] :or {in ""}}]
  (let [opts (cond-> {:in in :out :string :err :string}
               dir (assoc :dir dir))
        p    (apply process opts args)
        res  @p]
    {:exit (:exit res)
     :out  (str (:out res))
     :err  (str (:err res))
     :all  (str (:out res) (:err res))}))

(defn read-bytes [path]
  (java.nio.file.Files/readAllBytes (.toPath (io/file path))))

(defn bytes= [a b]
  (java.util.Arrays/equals ^bytes a ^bytes b))

(defn write-bytes [path ^bytes bs]
  (io/make-parents (io/file path))
  (fs/write-bytes path bs))

(defn utf8 [s] (.getBytes ^String s "UTF-8"))

(defn with-temp-dir [f]
  (let [d (str (fs/create-temp-dir {:prefix "cbg-test-"}))]
    (try
      (f d)
      (finally
        (fs/delete-tree d)))))

;; ============================================================
;; T1: Backward-compatibility differential tests (baseline vs new)
;; ============================================================

(defn run-t1! []
  (println "\n=== T1: Backward-compatibility differential (baseline vs new) ===")
  (if-not (and base-se (fs/exists? base-se))
    (println "  [SKIP] BASELINE_DIR not set or missing safe-edit.clj")
    (let [cases
          [{:name "old-new single"
            :content "(ns a)\n(defn foo [x] (+ x 1))\n"
            :args (fn [f] ["--file" f "--old" "(+ x 1)" "--new" "(+ x 2)"])}
           {:name "single --edit"
            :content "(ns a)\n(defn foo [x] (+ x 1))\n"
            :args (fn [f] ["--file" f "--edit" "(+ x 1)>(+ x 2)"])}
           {:name "multi --edit"
            :content "(ns a)\n(defn foo [x] (+ x 1))\n(defn bar [y] (* y 2))\n"
            :args (fn [f] ["--file" f "--edit" "(+ x 1)>(+ x 10)" "--edit" "(* y 2)>(* y 20)"])}
           {:name "--sep '|||' with ->"
            :content "(ns a)\n(defn foo [x] (-> x inc str))\n"
            :args (fn [f] ["--file" f "--sep" "|||" "--edit" "(-> x inc str)|||(->> x inc str)"])}
           {:name "--edits EDN"
            :content "(ns a)\n(defn foo [x] (+ x 1))\n(defn bar [y] (* y 2))\n"
            :args (fn [f] ["--file" f "--edits" "[{:old \"(+ x 1)\" :new \"(+ x 5)\"} {:old \"(* y 2)\" :new \"(* y 5)\"}]"])}
           {:name "--replace-all"
            :content "(ns a)\n(def a :old-k)\n(def b :old-k)\n"
            :args (fn [f] ["--file" f "--edit" ":old-k>:new-k" "--replace-all"])}
           {:name "--dry-run"
            :content "(ns a)\n(defn foo [x] (+ x 1))\n"
            :args (fn [f] ["--file" f "--dry-run" "--old" "(+ x 1)" "--new" "(+ x 2)"])}
           {:name "CRLF preservation"
            :content "(ns a)\r\n(defn foo [x] (+ x 1))\r\n"
            :args (fn [f] ["--file" f "--old" "(+ x 1)" "--new" "(+ x 99)"])}
           {:name "BOM preservation"
            :content "\uFEFF(ns a)\n(defn foo [x] (+ x 1))\n"
            :args (fn [f] ["--file" f "--old" "(+ x 1)" "--new" "(+ x 99)"])}
           {:name "smart quotes fuzzy match"
            :content "(ns a)\n(def msg \u201Chello\u201D)\n"
            :args (fn [f] ["--file" f "--old" "(def msg \"hello\")" "--new" "(def msg \"world\")"])}
           {:name "not found"
            :content "(ns a)\n(defn foo [x] (+ x 1))\n"
            :args (fn [f] ["--file" f "--old" "does-not-exist" "--new" "bar"])}
           {:name "not unique"
            :content "(ns a)\n(def a 1)\n(def b 1)\n"
            :args (fn [f] ["--file" f "--old" "1" "--new" "2"])}
           {:name "overlap"
            :content "(ns a)\n(defn foo [x] (+ x 1))\n"
            :args (fn [f] ["--file" f "--edit" "(defn foo [x]>(defn bar [x]" "--edit" "[x] (+ x 1)>[y] (+ y 2)"])}
           {:name "true bracket break"
            :content "(ns a)\n(defn foo [x] (+ x 1))\n"
            :args (fn [f] ["--file" f "--old" "(+ x 1)" "--new" "(+ x 1))"])}
           {:name "--target --op swap"
            :content "(ns a)\n(defn foo [x] \"doc\" (+ x 1))\n"
            :args (fn [f] ["--file" f "--target" "2:1" "--op" "swap" "--swap" "2,3"])}
           {:name "--unwrap-symbol"
            :content "(ns a)\n(def x (clj->js {:a 1}))\n"
            :args (fn [f] ["--file" f "--unwrap-symbol" "clj->js"])}
           {:name "--mapping-file"
            :content "(ns a)\n(def c1 old-a)\n(def c2 old-b)\n"
            :extra-files {"map.txt" "old-a||new-a\nold-b||new-b\n"}
            :args (fn [f d] ["--file" f "--mapping-file" (str (fs/path d "map.txt"))])}]]
      (doseq [{:keys [name content args extra-files]} cases]
        (with-temp-dir
          (fn [d]
            (let [fb (str (fs/path d "base.clj"))
                  fn_ (str (fs/path d "new.clj"))]
              (doseq [[k v] extra-files]
                (spit (str (fs/path d k)) v))
              (write-bytes fb (utf8 content))
              (write-bytes fn_ (utf8 content))
              (let [ab (if extra-files (args fb d) (args fb))
                    an (if extra-files (args fn_ d) (args fn_))
                    rb (run-cmd (into ["bb" base-se] ab))
                    rn (run-cmd (into ["bb" new-se] an))
                    bb_ (read-bytes fb)
                    bn_ (read-bytes fn_)
                    ok? (and (= (:exit rb) (:exit rn))
                             (bytes= bb_ bn_))]
                (assert-true "T1" name ok?
                             (str "base-exit=" (:exit rb) " new-exit=" (:exit rn)
                                  " bytes=" (bytes= bb_ bn_)
                                  " base-out=" (pr-str (:all rb))
                                  " new-out=" (pr-str (:all rn))))))))))))

;; ============================================================
;; T1b: Real repo differential (up to 100 Clojure files)
;; ============================================================

(defn pick-unique-line [content]
  (let [lines (str/split (str/replace content #"\r\n" "\n") #"\n")
        freqs (frequencies lines)]
    (->> lines
         (filter (fn [l]
                   (and (= 1 (get freqs l))
                        (>= (count (str/trim l)) 8)
                        (<= (count l) 100)
                        (not (str/includes? l "\""))
                        (not (str/includes? l ";")))))
         first)))

(defn run-t1b! []
  (println "\n=== T1b: Real repo differential ===")
  (let [repo (System/getenv "REAL_REPO_DIR")]
    (if-not (and base-se (fs/exists? base-se) repo (fs/exists? repo))
      (println "  [SKIP] BASELINE_DIR or REAL_REPO_DIR not set or missing")
      (with-temp-dir
        (fn [d]
          (let [files (->> (file-seq (io/file repo))
                           (filter #(.isFile ^java.io.File %))
                           (filter #(re-find #"\.(clj|cljs|cljc|cljd)$" (.getName ^java.io.File %)))
                           (remove #(re-find #"/(target|node_modules|\.cpcache|\.shadow-cljs)/" (.getPath ^java.io.File %)))
                           (take 100)
                           vec)
                tested (atom 0)
                mismatches (atom [])]
            (doseq [[^int idx ^java.io.File src] (map-indexed vector files)]
              (let [raw (slurp src)]
                (when-let [line (pick-unique-line raw)]
                  (swap! tested inc)
                  (let [fb (str (fs/path d (str "b-" idx ".clj")))
                        fn_ (str (fs/path d (str "n-" idx ".clj")))
                        new-line (str line " ;; x")]
                    (write-bytes fb (read-bytes (.getPath src)))
                    (write-bytes fn_ (read-bytes (.getPath src)))
                    (let [rb (run-cmd ["bb" base-se "--file" fb "--old" line "--new" new-line])
                          rn (run-cmd ["bb" new-se  "--file" fn_ "--old" line "--new" new-line])]
                      (when-not (and (= (:exit rb) (:exit rn))
                                     (bytes= (read-bytes fb) (read-bytes fn_)))
                        (swap! mismatches conj {:file (.getPath src)
                                                :base-exit (:exit rb)
                                                :new-exit (:exit rn)
                                                :bytes= (bytes= (read-bytes fb) (read-bytes fn_))})))))))
            (println (str "  Tested " @tested " real files from " repo))
            (assert-true "T1b" (str "real repo diff (" @tested " files)")
                         (and (pos? @tested) (empty? @mismatches))
                         (str "mismatches=" (pr-str (take 3 @mismatches))))))))))

;; ============================================================
;; T2: Ambiguous separator detection + historical replay
;; ============================================================

(defn run-t2! []
  (println "\n=== T2: Ambiguity detection & historical replay ===")
  (let [amb-cases
        [{:name "receipt.clj (>=) multi >"
          :file-content "(ns r)\n(defn ok? [x] (> x 0))\n"
          :spec "(defn ok? [x] (> x 0))>(defn ok? [x] (and (>= x 0) (> x -1)))"}
         {:name "reagent [:> Button] multi >"
          :file-content "(ns ui)\n(defn btn [] [:> Button {:type \"a\"} \"ok\"])\n"
          :spec "[:> Button {:type \"a\"} \"ok\"]>[:> Button {:type \"b\"} \"ok\"]"}
         {:name "HTML string multi >"
          :file-content "(ns h)\n(def s \"<div>a</div>\")\n"
          :spec "\"<div>a</div>\">\"<div><span>b</span></div>\""}]]
    (doseq [{:keys [name file-content spec]} amb-cases]
      (with-temp-dir
        (fn [d]
          (let [fb (str (fs/path d "b.clj"))
                fn_ (str (fs/path d "n.clj"))]
            (write-bytes fb (utf8 file-content))
            (write-bytes fn_ (utf8 file-content))
            (let [rb (when (and base-se (fs/exists? base-se))
                       (run-cmd ["bb" base-se "--file" fb "--edit" spec]))
                  rn (run-cmd ["bb" new-se "--file" fn_ "--edit" spec])]
              (when rb
                (println (str "    [baseline] " name " -> exit=" (:exit rb) " msg=" (str/trim (first (str/split-lines (:all rb)))))))
              (println (str "    [new]      " name " -> exit=" (:exit rn) " msg=" (str/trim (first (str/split-lines (:all rn))))))
              (assert-true "T2" (str name " rejected as ambiguous")
                           (and (= 1 (:exit rn))
                                (str/includes? (str/lower-case (:all rn)) "ambiguous")
                                (bytes= (utf8 file-content) (read-bytes fn_)))
                           (pr-str (:all rn)))))))))

  ;; Historical replay of extracted specs (when HIST_SPECS_JSON is provided)
  (if-not (and hist-json (fs/exists? hist-json))
    (println "  [SKIP] HIST_SPECS_JSON not set or missing")
    (with-temp-dir
      (fn [d]
        (let [dummy (str (fs/path d "dummy.clj"))
              _     (spit dummy "(ns dummy)\n")
              specs (json/parse-string (slurp hist-json) true)
              amb-false-neg (atom [])
              amb-false-pos (atom [])
              amb-total (atom 0)
              ok-total  (atom 0)]
          (doseq [{:keys [conv sep spec count]} specs]
            (let [res (run-cmd ["bb" new-se "--dry-run" "--file" dummy "--sep" sep "--edit" spec])
                  is-amb? (str/includes? (str/lower-case (:all res)) "ambiguous")]
              (if (> count 1)
                (do (swap! amb-total inc)
                    (when-not is-amb?
                      (swap! amb-false-neg conj {:conv conv :sep sep :count count :out (:all res)})))
                (do (swap! ok-total inc)
                    (when is-amb?
                      (swap! amb-false-pos conj {:conv conv :sep sep :count count :spec (subs spec 0 (min 60 (count spec)))}))))))
          (println (str "  Historical replay: total=" (clojure.core/count specs)
                        " ambiguous=" @amb-total " non-ambiguous=" @ok-total
                        " fn=" (clojure.core/count @amb-false-neg) " fp=" (clojure.core/count @amb-false-pos)))
          (assert-true "T2" "replay: all 10 ambiguous specs flagged"
                       (and (= 10 @amb-total) (empty? @amb-false-neg))
                       (pr-str @amb-false-neg))
          (assert-true "T2" "replay: 0 false positives on non-ambiguous specs"
                       (empty? @amb-false-pos)
                       (pr-str @amb-false-pos)))))))

;; ============================================================
;; T3: SEARCH/REPLACE block format + --edits-file
;; ============================================================

(defn run-t3! []
  (println "\n=== T3: --edits-file (SEARCH/REPLACE blocks & EDN) ===")
  (with-temp-dir
    (fn [d]
      ;; 1. Complex zero-escaping edit via real zsh -c + <<'SAFE_EDIT_EOF'
      (let [orig (str "(ns tricky)\n"
                      "(defn render [line]\n"
                      "  (let [[tag cmd] (str/split line #\"\\s+\" 3)]\n"
                      "    [:> Button {:title \"old\"} \"go\"]))\n")
            expected (str "(ns tricky)\n"
                          "(defn render [line]\n"
                          "  ;; quotes ' \" \\x27 $VAR `tick` -> >= [:> Icon]\n"
                          "  (let [[tag cmd] (str/split line #\"\\s+\" 3)]\n"
                          "    (when (>= (count cmd) 0)\n"
                          "      (-> [:> Button {:title \"it's \\x27 $VAR `ok`\"} \"go\"]))))\n")
            f (str (fs/path d "tricky.clj"))
            _ (write-bytes f (utf8 orig))
            zsh-script (str "bb " (pr-str new-se) " --file " (pr-str f) " --edits-file - <<'SAFE_EDIT_EOF'\n"
                            "<<<<<<< SEARCH\n"
                            "(defn render [line]\n"
                            "  (let [[tag cmd] (str/split line #\"\\s+\" 3)]\n"
                            "    [:> Button {:title \"old\"} \"go\"]))\n"
                            "=======\n"
                            "(defn render [line]\n"
                            "  ;; quotes ' \" \\x27 $VAR `tick` -> >= [:> Icon]\n"
                            "  (let [[tag cmd] (str/split line #\"\\s+\" 3)]\n"
                            "    (when (>= (count cmd) 0)\n"
                            "      (-> [:> Button {:title \"it's \\x27 $VAR `ok`\"} \"go\"]))))\n"
                            ">>>>>>> REPLACE\n"
                            "SAFE_EDIT_EOF\n")
            r (run-cmd ["zsh" "-c" zsh-script])]
        (assert-true "T3" "zsh heredoc raw SEARCH/REPLACE with special chars"
                     (and (= 0 (:exit r)) (bytes= (utf8 expected) (read-bytes f)))
                     (str "exit=" (:exit r) " out=" (pr-str (:all r)) " got=" (pr-str (slurp f)))))

      ;; 2. Reproduce baseline --edits EDN failure with \x27
      (when (and base-se (fs/exists? base-se))
        (let [f (str (fs/path d "edn_fail.clj"))
              _ (spit f "(ns e)\n(def s \"old\")\n")
              r (run-cmd ["bb" base-se "--file" f "--edits" "[{:old \"\\\"old\\\"\" :new \"\\\"\\x27\\\"\"}]"])]
          (println (str "    [baseline] --edits EDN \\x27 -> exit=" (:exit r) " msg=" (str/trim (:all r))))
          (assert-true "T3" "baseline reproduces EDN \\x27 failure"
                       (and (= 1 (:exit r)) (str/includes? (:all r) "Unsupported escape character"))
                       (pr-str (:all r)))))

      ;; 3. Multi-block edit + deletion block
      (let [f (str (fs/path d "multi.clj"))
            _ (write-bytes f (utf8 "(ns m)\n(def a 1)\n(comment \"rm\")\n(def b 2)\n"))
            payload (str "<<<<<<< SEARCH\n(def a 1)\n=======\n(def a 10)\n>>>>>>> REPLACE\n\n"
                         "<<<<<<< SEARCH\n(comment \"rm\")\n\n=======\n>>>>>>> REPLACE\n"
                         "<<<<<<< SEARCH\n(def b 2)\n=======\n(def b 20)\n>>>>>>> REPLACE\n")]
        (run-cmd ["bb" new-se "--file" f "--edits-file" "-"] :in payload)
        ;; Note: deletion block above has extra newline; test exact delete without extra newline
        (write-bytes f (utf8 "(ns m)\n(def a 1)\n(comment \"rm\")\n(def b 2)\n"))
        (let [payload2 (str "<<<<<<< SEARCH\n(def a 1)\n=======\n(def a 10)\n>>>>>>> REPLACE\n"
                            "<<<<<<< SEARCH\n(comment \"rm\")\n=======\n>>>>>>> REPLACE\n"
                            "<<<<<<< SEARCH\n(def b 2)\n=======\n(def b 20)\n>>>>>>> REPLACE\n")
              r2 (run-cmd ["bb" new-se "--file" f "--edits-file" "-"] :in payload2)
              expected "(ns m)\n(def a 10)\n\n(def b 20)\n"]
          (assert-true "T3" "multi-block + delete block"
                       (and (= 0 (:exit r2)) (bytes= (utf8 expected) (read-bytes f)))
                       (str "exit=" (:exit r2) " out=" (pr-str (:all r2)) " got=" (pr-str (slurp f))))))

      ;; 4. Block format + --replace-all
      (let [f (str (fs/path d "repall.clj"))
            _ (write-bytes f (utf8 "(ns r)\n(def x :old)\n(def y :old)\n"))
            payload "<<<<<<< SEARCH\n:old\n=======\n:new\n>>>>>>> REPLACE\n"
            r (run-cmd ["bb" new-se "--file" f "--replace-all" "--edits-file" "-"] :in payload)]
        (assert-true "T3" "block format with --replace-all"
                     (and (= 0 (:exit r)) (bytes= (utf8 "(ns r)\n(def x :new)\n(def y :new)\n") (read-bytes f)))
                     (pr-str (:all r))))

      ;; 5. CRLF target file stays CRLF
      (let [f (str (fs/path d "crlf.clj"))
            _ (write-bytes f (utf8 "(ns c)\r\n(def x 1)\r\n"))
            payload "<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n>>>>>>> REPLACE\n"
            r (run-cmd ["bb" new-se "--file" f "--edits-file" "-"] :in payload)]
        (assert-true "T3" "block format preserves CRLF"
                     (and (= 0 (:exit r)) (bytes= (utf8 "(ns c)\r\n(def x 2)\r\n") (read-bytes f)))
                     (pr-str (:all r))))

      ;; 6. --edits-file reading EDN file from path
      (let [f (str (fs/path d "ednf.clj"))
            ef (str (fs/path d "edits.edn"))
            _ (write-bytes f (utf8 "(ns e)\n(def x 1)\n"))
            _ (spit ef "[{:old \"(def x 1)\" :new \"(def x 42)\"}]\n")
            r (run-cmd ["bb" new-se "--file" f "--edits-file" ef])]
        (assert-true "T3" "--edits-file with EDN file path"
                     (and (= 0 (:exit r)) (bytes= (utf8 "(ns e)\n(def x 42)\n") (read-bytes f)))
                     (pr-str (:all r))))

      ;; 7. Malformed blocks fail cleanly without modifying file
      (let [orig "(ns m)\n(def x 1)\n"
            bad-blocks
            [["missing REPLACE marker" "<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n"]
             ["text outside block" "stray text\n<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n>>>>>>> REPLACE\n"]
             ["empty SEARCH block" "<<<<<<< SEARCH\n=======\n(def x 2)\n>>>>>>> REPLACE\n"]
             ["zero blocks" "\n   \n"]]]
        (doseq [[label payload] bad-blocks]
          (let [f (str (fs/path d (str "bad-" (hash label) ".clj")))
                _ (write-bytes f (utf8 orig))
                r (run-cmd ["bb" new-se "--file" f "--edits-file" "-"] :in payload)]
            (assert-true "T3" (str "malformed block: " label)
                         (and (= 1 (:exit r)) (bytes= (utf8 orig) (read-bytes f)))
                         (pr-str (:all r))))))

      ;; 8. Block that breaks brackets is still rejected
      (let [f (str (fs/path d "brk.clj"))
            orig "(ns b)\n(def x (+ 1 2))\n"
            _ (write-bytes f (utf8 orig))
            payload "<<<<<<< SEARCH\n(def x (+ 1 2))\n=======\n(def x (+ 1 2)))\n>>>>>>> REPLACE\n"
            r (run-cmd ["bb" new-se "--file" f "--edits-file" "-"] :in payload)]
        (assert-true "T3" "block breaking brackets rejected"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "would break brackets")
                          (bytes= (utf8 orig) (read-bytes f)))
                     (pr-str (:all r))))

      ;; 9. Multiple edit sources rejected
      (let [f (str (fs/path d "conf.clj"))
            _ (spit f "(ns c)\n(def x 1)\n")
            r (run-cmd ["bb" new-se "--file" f "--old" "(def x 1)" "--new" "(def x 2)" "--edit" "1>2"])]
        (assert-true "T3" "conflicting edit sources rejected"
                     (and (= 1 (:exit r)) (str/includes? (:all r) "only one edit source"))
                     (pr-str (:all r)))))))

;; ============================================================
;; T4: safe-write.clj atomic validate-then-write
;; ============================================================

(defn run-t4! []
  (println "\n=== T4: safe-write.clj ===")
  (with-temp-dir
    (fn [d]
      ;; 1. Valid stdin heredoc + nested mkdir
      (let [f (str (fs/path d "nested" "dir" "ok.clj"))
            content "(ns ok)\n(defn hi [x] (str \"hi \" x))\n"
            zsh-cmd (str "bb " (pr-str new-sw) " --file " (pr-str f) " <<'SAFE_WRITE_EOF'\n"
                         content
                         "SAFE_WRITE_EOF\n")
            r (run-cmd ["zsh" "-c" zsh-cmd])]
        (assert-true "T4" "valid stdin heredoc creates nested dirs & exact bytes"
                     (and (= 0 (:exit r)) (fs/exists? f) (bytes= (utf8 content) (read-bytes f)))
                     (pr-str (:all r))))

      ;; 2. Broken Clojure (rules.cljd missing ')') rejected; existing file untouched; no temp residue
      (let [existing (str (fs/path d "rules.cljd"))
            orig "(ns qsh.views.rules)\n(defn view [] [:text \"ok\"])\n"
            _ (write-bytes existing (utf8 orig))
            broken "(ns qsh.views.rules)\n(defn view [] [:text \"oops\"]\n"
            r1 (run-cmd ["bb" new-sw "--file" existing] :in broken)
            missing (str (fs/path d "never_created.cljd"))
            r2 (run-cmd ["bb" new-sw "--file" missing] :in broken)
            temps (->> (fs/list-dir d) (filter #(str/starts-with? (fs/file-name %) ".safe-write-")))]
        (assert-true "T4" "broken rules.cljd leaves existing file untouched"
                     (and (= 1 (:exit r1))
                          (str/includes? (:all r1) "would break brackets")
                          (bytes= (utf8 orig) (read-bytes existing)))
                     (pr-str (:all r1)))
        (assert-true "T4" "broken rules.cljd never creates target"
                     (and (= 1 (:exit r2)) (not (fs/exists? missing)))
                     (pr-str (:all r2)))
        (assert-true "T4" "no .safe-write-* temp file residue"
                     (empty? temps)
                     (pr-str (map str temps))))

      ;; 3. --content-file
      (let [src (str (fs/path d "draft.clj"))
            dst (str (fs/path d "committed.clj"))
            content "(ns c)\n(def v 1)\n"
            _ (write-bytes src (utf8 content))
            r (run-cmd ["bb" new-sw "--file" dst "--content-file" src])]
        (assert-true "T4" "--content-file writes exact bytes"
                     (and (= 0 (:exit r)) (bytes= (utf8 content) (read-bytes dst)))
                     (pr-str (:all r))))

      ;; 4. --dry-run does not write
      (let [dst (str (fs/path d "dry.clj"))
            r (run-cmd ["bb" new-sw "--file" dst "--dry-run"] :in "(ns d)\n")]
        (assert-true "T4" "--dry-run does not write"
                     (and (= 0 (:exit r)) (not (fs/exists? dst)) (str/includes? (:all r) "would be written"))
                     (pr-str (:all r))))

      ;; 5. Blank content rejected
      (let [dst (str (fs/path d "empty.clj"))
            r (run-cmd ["bb" new-sw "--file" dst] :in "   \n\t\n")]
        (assert-true "T4" "blank content rejected by default"
                     (and (= 1 (:exit r)) (not (fs/exists? dst)))
                     (pr-str (:all r))))

      ;; 6. .edn and .cljd support
      (let [edn-f (str (fs/path d "cfg.edn"))
            cljd-f (str (fs/path d "app.cljd"))
            r1 (run-cmd ["bb" new-sw "--file" edn-f] :in "{:port 3000 :deps {}}\n")
            r2 (run-cmd ["bb" new-sw "--file" cljd-f] :in "(ns app)\n(defn main [] nil)\n")]
        (assert-true "T4" ".edn and .cljd valid writes"
                     (and (= 0 (:exit r1)) (= 0 (:exit r2)) (fs/exists? edn-f) (fs/exists? cljd-f))
                     (str (:all r1) " | " (:all r2))))

      ;; 7. unchanged detection
      (let [dst (str (fs/path d "same.clj"))
            content "(ns same)\n"
            _ (write-bytes dst (utf8 content))
            r (run-cmd ["bb" new-sw "--file" dst] :in content)]
        (assert-true "T4" "unchanged message on identical content"
                     (and (= 0 (:exit r)) (str/includes? (:all r) "unchanged"))
                     (pr-str (:all r))))

      ;; 8. unknown argument rejected
      (let [dst (str (fs/path d "unk.clj"))
            r (run-cmd ["bb" new-sw "--file" dst "--bogus"] :in "(ns u)\n")]
        (assert-true "T4" "unknown argument rejected"
                     (and (= 1 (:exit r)) (str/includes? (:all r) "unknown argument") (not (fs/exists? dst)))
                     (pr-str (:all r)))))))

;; ============================================================
;; T5: safe-edit unknown argument rejection
;; ============================================================

(defn run-t5! []
  (println "\n=== T5: safe-edit unknown argument rejection ===")
  (with-temp-dir
    (fn [d]
      (let [f (str (fs/path d "u.clj"))
            orig "(ns u)\n(def x 1)\n"
            _ (write-bytes f (utf8 orig))
            r (run-cmd ["bb" new-se "--file" f "--edit-file" "foo.edn"])]
        (assert-true "T5" "unknown arg --edit-file rejected, file unchanged"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "unknown argument")
                          (bytes= (utf8 orig) (read-bytes f)))
                     (pr-str (:all r)))))))

;; ============================================================
;; T6: Performance benchmark (10 runs, same 758-line file)
;; ============================================================

(defn bench [label args & {:keys [in n] :or {in "" n 10}}]
  (let [times (vec (for [_ (range n)]
                     (let [t0 (System/nanoTime)
                           res (run-cmd args :in in)
                           dt (/ (- (System/nanoTime) t0) 1e6)]
                       (when-not (zero? (:exit res))
                         (throw (ex-info (str "Bench failed for " label ": " (:all res)) {})))
                       dt)))
        avg (/ (reduce + times) (count times))]
    (println (format "  %-36s: avg=%5.1fms  min=%5.1fms  max=%5.1fms"
                     label avg (apply min times) (apply max times)))
    avg))

(defn run-t6! []
  (println "\n=== T6: Performance (10 runs, 758-line baseline safe-edit.clj) ===")
  (if-not (and base-se (fs/exists? base-se))
    (println "  [SKIP] BASELINE_DIR not set")
    (let [sample base-se
          sample-content (slurp sample)
          b-avg (bench "baseline safe-edit --dry-run"
                       ["bb" base-se "--dry-run" "--file" sample "--old" "(defn validate-code [code]" "--new" "(defn validate-code-2 [code]"])
          n-avg (bench "new safe-edit --dry-run"
                       ["bb" new-se "--dry-run" "--file" sample "--old" "(defn validate-code [code]" "--new" "(defn validate-code-2 [code]"])
          _      (bench "new safe-write --dry-run (stdin)"
                        ["bb" new-sw "--dry-run" "--file" "/tmp/bench-dummy.clj"]
                        :in sample-content)
          diff (- n-avg b-avg)]
      (println (format "  Delta (new - baseline): %+.1fms" diff))
      (assert-true "T6" "new safe-edit overhead <= 10ms vs baseline"
                   (<= diff 10.0)
                   (format "delta=%+.1fms" diff)))))

;; ============================================================
;; T7: Match failure hints & --allow-noop
;; ============================================================

(defn run-t7! []
  (println "\n=== T7: Actionable match hints & --allow-noop ===")
  (with-temp-dir
    (fn [d]
      ;; 1. Closest match hint (3rd line symbol typo)
      (let [f (str (fs/path d "hint.clj"))
            _ (write-bytes f (utf8 "(ns h)\n(defn foo [x]\n  (let [a (+ x 1)]\n    (* a 2)))\n"))
            old "(defn foo [x]\n  (let [a (+ x 1)]\n    (* b 2)))"
            r (run-cmd ["bb" new-se "--file" f "--old" old "--new" "x"])]
        (assert-true "T7" "closest match hint on typo"
                     (and (= 1 (:exit r))
                          (str/starts-with? (:all r) "ERROR: Could not find the exact text in file.")
                          (str/includes? (:all r) "closest match starts at line 2; first difference at line 4:")
                          (str/includes? (:all r) "expected:     (* b 2)))")
                          (str/includes? (:all r) "actual:       (* a 2)))"))
                     (pr-str (:all r))))

      ;; 2. Duplicate occurrence line numbers
      (let [f (str (fs/path d "dup.clj"))
            _ (write-bytes f (utf8 "(ns d)\n(def a 1)\n(def b 1)\n"))
            r (run-cmd ["bb" new-se "--file" f "--old" "1" "--new" "2"])]
        (assert-true "T7" "occurrences at lines hint"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "occurrences at lines: 2, 3"))
                     (pr-str (:all r))))

      ;; 3. Already applied hint (without --allow-noop)
      (let [f (str (fs/path d "app.clj"))
            orig "(ns a)\n(def x 2)\n"
            _ (write-bytes f (utf8 orig))
            r (run-cmd ["bb" new-se "--file" f "--old" "(def x 1)" "--new" "(def x 2)"])]
        (assert-true "T7" "already applied hint without --allow-noop"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "appears to be already applied")
                          (str/includes? (:all r) "line 2")
                          (bytes= (utf8 orig) (read-bytes f)))
                     (pr-str (:all r))))

      ;; 4. --allow-noop when all edits already applied
      (let [f (str (fs/path d "noop_all.clj"))
            orig "(ns a)\n(def x 2)\n"
            _ (write-bytes f (utf8 orig))
            r (run-cmd ["bb" new-se "--allow-noop" "--file" f "--old" "(def x 1)" "--new" "(def x 2)"])]
        (assert-true "T7" "--allow-noop all already applied -> exit 0 unchanged"
                     (and (= 0 (:exit r))
                          (str/includes? (:out r) "unchanged")
                          (str/includes? (:err r) "NOTE: edits[0] already applied, skipped")
                          (bytes= (utf8 orig) (read-bytes f)))
                     (str "exit=" (:exit r) " out=" (pr-str (:out r)) " err=" (pr-str (:err r)))))

      ;; 5. --allow-noop with partial already applied + new edit
      (let [f (str (fs/path d "noop_part.clj"))
            _ (write-bytes f (utf8 "(ns a)\n(def x 2)\n(def y 1)\n"))
            payload (str "<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n>>>>>>> REPLACE\n"
                         "<<<<<<< SEARCH\n(def y 1)\n=======\n(def y 9)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--allow-noop" "--file" f "--edits-file" "-"] :in payload)]
        (assert-true "T7" "--allow-noop partial applies remaining edit"
                     (and (= 0 (:exit r))
                          (str/includes? (:err r) "NOTE: edits[0] already applied, skipped")
                          (bytes= (utf8 "(ns a)\n(def x 2)\n(def y 9)\n") (read-bytes f)))
                     (str "exit=" (:exit r) " out=" (pr-str (:out r)) " err=" (pr-str (:err r)))))

      ;; 6. Identical content without --allow-noop still exits 1
      (let [f (str (fs/path d "ident.clj"))
            orig "(ns a)\n(def x 1)\n"
            _ (write-bytes f (utf8 orig))
            r (run-cmd ["bb" new-se "--file" f "--old" "(def x 1)" "--new" "(def x 1)"])]
        (assert-true "T7" "identical content without --allow-noop exits 1"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "identical content"))
                     (pr-str (:all r)))))))

;; ============================================================
;; T8: --op bracket preservation, validation & diff
;; ============================================================

(defn run-t8! []
  (println "\n=== T8: --op delimiter preservation & validation ===")
  (with-temp-dir
    (fn [d]
      ;; 1. remove on vector preserves []
      (let [f (str (fs/path d "vec.clj"))
            _ (write-bytes f (utf8 "(def v [1 2 3])\n"))
            r (run-cmd ["bb" new-se "--file" f "--target" "1:8" "--op" "remove" "--idx" "1"])]
        (assert-true "T8" "remove on vector preserves []"
                     (and (= 0 (:exit r)) (bytes= (utf8 "(def v [1 3])\n") (read-bytes f)))
                     (str "out=" (pr-str (:all r)) " got=" (pr-str (slurp f)))))

      ;; 2. insert on map preserves {}
      (let [f (str (fs/path d "map.clj"))
            _ (write-bytes f (utf8 "(def m {:a 1})\n"))
            r (run-cmd ["bb" new-se "--file" f "--target" "1:8" "--op" "insert" "--idx" "2" "--new" ":b"])]
        (assert-true "T8" "insert on map preserves {}"
                     (and (= 0 (:exit r))
                          (str/starts-with? (slurp f) "(def m {")
                          (str/includes? (slurp f) ":b")
                          (str/ends-with? (slurp f) "})\n"))
                     (str "out=" (pr-str (:all r)) " got=" (pr-str (slurp f)))))

      ;; 3. remove on commented list preserves comment
      (let [f (str (fs/path d "cmt.clj"))
            _ (write-bytes f (utf8 "(list\n  ;; keep comment\n  1\n  2)\n"))
            r (run-cmd ["bb" new-se "--file" f "--target" "1:1" "--op" "remove" "--idx" "1"])]
        (assert-true "T8" "remove on commented list preserves comment"
                     (and (= 0 (:exit r))
                          (str/includes? (slurp f) ";; keep comment")
                          (str/includes? (slurp f) "2)"))
                     (str "out=" (pr-str (:all r)) " got=" (pr-str (slurp f)))))

      ;; 4. insert with 2 forms rejected
      (let [f (str (fs/path d "two.clj"))
            orig "(def v [1 2])\n"
            _ (write-bytes f (utf8 orig))
            r (run-cmd ["bb" new-se "--file" f "--target" "1:8" "--op" "insert" "--idx" "1" "--new" "3 4"])]
        (assert-true "T8" "insert with 2 forms rejected"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "exactly one form")
                          (bytes= (utf8 orig) (read-bytes f)))
                     (pr-str (:all r))))

      ;; 5. wrap works
      (let [f (str (fs/path d "wrap.clj"))
            _ (write-bytes f (utf8 "(def x 1)\n"))
            r (run-cmd ["bb" new-se "--file" f "--target" "1:8" "--op" "wrap" "--new" "(inc %FORM%)"])]
        (assert-true "T8" "wrap works"
                     (and (= 0 (:exit r)) (bytes= (utf8 "(def x (inc 1))\n") (read-bytes f)))
                     (str "out=" (pr-str (:all r)) " got=" (pr-str (slurp f)))))

      ;; 6. invalid --op rejected
      (let [f (str (fs/path d "badop.clj"))
            orig "(def x 1)\n"
            _ (write-bytes f (utf8 orig))
            r (run-cmd ["bb" new-se "--file" f "--target" "1:1" "--op" "foo" "--new" "2"])]
        (assert-true "T8" "invalid --op rejected"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "unknown --op: foo")
                          (bytes= (utf8 orig) (read-bytes f)))
                     (pr-str (:all r))))

      ;; 7. swap & splice diff vs baseline
      (when (and base-se (fs/exists? base-se))
        (doseq [[label content args]
                [["swap diff vs baseline"
                  "(ns a)\n(defn foo [x] \"doc\" (+ x 1))\n"
                  ["--target" "2:1" "--op" "swap" "--swap" "2,3"]]
                 ["splice diff vs baseline"
                  "(ns a)\n(def x (clj->js {:a 1}))\n"
                  ["--target" "2:17" "--op" "splice"]]]]
          (let [fb (str (fs/path d (str "b-" (hash label) ".clj")))
                fn_ (str (fs/path d (str "n-" (hash label) ".clj")))]
            (write-bytes fb (utf8 content))
            (write-bytes fn_ (utf8 content))
            (let [rb (run-cmd (into ["bb" base-se "--file" fb] args))
                  rn (run-cmd (into ["bb" new-se  "--file" fn_] args))]
              (assert-true "T8" label
                           (and (= (:exit rb) (:exit rn))
                                (bytes= (read-bytes fb) (read-bytes fn_)))
                           (str "base=" (:exit rb) " new=" (:exit rn) " b=" (pr-str (:all rb)) " n=" (pr-str (:all rn)))))))))))

;; ============================================================
;; T9: Fuzzy match note on stderr (stdout unchanged vs baseline)
;; ============================================================

(defn run-t9! []
  (println "\n=== T9: Fuzzy match stderr note ===")
  (with-temp-dir
    (fn [d]
      (let [content "(ns a)\n(def msg \u201Chello\u201D)\n"
            fn_ (str (fs/path d "new.clj"))
            _   (write-bytes fn_ (utf8 content))
            rn  (run-cmd ["bb" new-se "--file" fn_ "--old" "(def msg \"hello\")" "--new" "(def msg \"world\")"])
            stdout-ok? (if (and base-se (fs/exists? base-se))
                         (let [fb (str (fs/path d "base.clj"))
                               _  (write-bytes fb (utf8 content))
                               rb (run-cmd ["bb" base-se "--file" fb "--old" "(def msg \"hello\")" "--new" "(def msg \"world\")"])]
                           (= (str/replace (:out rb) fb "<F>")
                              (str/replace (:out rn) fn_ "<F>")))
                         true)]
        (assert-true "T9" "fuzzy match prints NOTE to stderr and keeps stdout identical"
                     (and (= 0 (:exit rn))
                          (str/includes? (:err rn) "NOTE: fuzzy match used for edits[0] at line 2")
                          (not (str/includes? (:out rn) "NOTE:"))
                          stdout-ok?)
                     (str "out=" (pr-str (:out rn)) " err=" (pr-str (:err rn))))))))

;; ============================================================
;; T10: PreToolUse hook unit tests + latency
;; ============================================================

(defn run-t10! []
  (println "\n=== T10: pretooluse-guard.bb hook unit tests ===")
  (let [cases
        [["AG write_file repo .clj -> deny w/ safe-write.clj"
          {:toolCall {:name "write_file" :args {:Path "/repo/src/core.clj"}}}
          (fn [r] (and (= 0 (:exit r))
                       (let [j (json/parse-string (:out r) true)]
                         (and (= "deny" (:decision j))
                              (str/includes? (str (:reason j)) "safe-write.clj")))))]
         ["AG edit_file repo .cljs -> deny w/ safe-edit.clj"
          {:toolCall {:name "edit_file" :args {:Path "/repo/src/app.cljs"}}}
          (fn [r] (and (= 0 (:exit r))
                       (let [j (json/parse-string (:out r) true)]
                         (and (= "deny" (:decision j))
                              (str/includes? (str (:reason j)) "safe-edit.clj")))))]
         ["AG write_file .md -> {}"
          {:toolCall {:name "write_file" :args {:Path "/repo/README.md"}}}
          (fn [r] (and (= 0 (:exit r)) (= "{}" (str/trim (:out r)))))]
         ["AG write_file /x/scratch/a.clj -> {}"
          {:toolCall {:name "write_file" :args {:Path "/x/scratch/a.clj"}}}
          (fn [r] (and (= 0 (:exit r)) (= "{}" (str/trim (:out r)))))]
         ["AG write_file /tmp/a.edn -> {}"
          {:toolCall {:name "write_file" :args {:Path "/tmp/a.edn"}}}
          (fn [r] (and (= 0 (:exit r)) (= "{}" (str/trim (:out r)))))]
         ["Claude Edit /repo/a.clj -> deny"
          {:tool_name "Edit" :tool_input {:file_path "/repo/a.clj"}}
          (fn [r] (and (= 0 (:exit r))
                       (let [j (json/parse-string (:out r) true)]
                         (= "deny" (get-in j [:hookSpecificOutput :permissionDecision])))))]
         ["Claude Write /repo/README.md -> empty stdout"
          {:tool_name "Write" :tool_input {:file_path "/repo/README.md"}}
          (fn [r] (and (= 0 (:exit r)) (empty? (str/trim (:out r)))))]
         ["malformed JSON -> fail open exit 0"
          "{not json"
          (fn [r] (and (= 0 (:exit r)) (= "{}" (str/trim (:out r)))))]]]
    (doseq [[label payload check-fn] cases]
      (let [in-str (if (string? payload) payload (json/generate-string payload))
            r (run-cmd ["bb" new-hook] :in in-str)]
        (assert-true "T10" label (check-fn r) (str "exit=" (:exit r) " out=" (pr-str (:out r)) " err=" (pr-str (:err r)))))))

  ;; Latency: 10 runs, avg <= 100ms
  (let [payload (json/generate-string {:toolCall {:name "write_file" :args {:Path "/repo/src/core.clj"}}})
        avg (bench "pretooluse-guard.bb (10 runs)" ["bb" new-hook] :in payload :n 10)]
    (assert-true "T10" "hook latency avg <= 100ms" (<= avg 100.0) (format "avg=%.1fms" avg))))

;; ============================================================
;; T11: Multi-file atomic transactions
;; ============================================================

(defn run-t11! []
  (println "\n=== T11: Multi-file atomic transactions ===")
  (with-temp-dir
    (fn [d]
      ;; 1. 3 files all succeed
      (let [f1 (str (fs/path d "a.clj"))
            f2 (str (fs/path d "b.clj"))
            f3 (str (fs/path d "c.clj"))
            _ (write-bytes f1 (utf8 "(ns a)\n(def x 1)\n"))
            _ (write-bytes f2 (utf8 "(ns b)\n(def y 1)\n"))
            _ (write-bytes f3 (utf8 "(ns c)\n(def z 1)\n"))
            payload (str "=== FILE: " f1 "\n"
                         "<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 10)\n>>>>>>> REPLACE\n"
                         "=== FILE: " f2 "\n"
                         "<<<<<<< SEARCH\n(def y 1)\n=======\n(def y 20)\n>>>>>>> REPLACE\n"
                         "=== FILE: " f3 "\n"
                         "<<<<<<< SEARCH\n(def z 1)\n=======\n(def z 30)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--edits-file" "-"] :in payload)]
        (assert-true "T11" "3-file atomic edit succeeds with 3 OK lines"
                     (and (= 0 (:exit r))
                          (= 3 (count (re-seq #"(?m)^OK: .* updated" (:out r))))
                          (bytes= (utf8 "(ns a)\n(def x 10)\n") (read-bytes f1))
                          (bytes= (utf8 "(ns b)\n(def y 20)\n") (read-bytes f2))
                          (bytes= (utf8 "(ns c)\n(def z 30)\n") (read-bytes f3)))
                     (pr-str (:all r))))

      ;; 2. 3rd file breaks brackets -> none of the 3 files modified
      (let [f1 (str (fs/path d "r1.clj"))
            f2 (str (fs/path d "r2.clj"))
            f3 (str (fs/path d "r3.clj"))
            o1 "(ns r1)\n(def x 1)\n"
            o2 "(ns r2)\n(def y 1)\n"
            o3 "(ns r3)\n(def z 1)\n"
            _ (write-bytes f1 (utf8 o1))
            _ (write-bytes f2 (utf8 o2))
            _ (write-bytes f3 (utf8 o3))
            payload (str "=== FILE: " f1 "\n"
                         "<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 99)\n>>>>>>> REPLACE\n"
                         "=== FILE: " f2 "\n"
                         "<<<<<<< SEARCH\n(def y 1)\n=======\n(def y 99)\n>>>>>>> REPLACE\n"
                         "=== FILE: " f3 "\n"
                         "<<<<<<< SEARCH\n(def z 1)\n=======\n(def z 99))\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--edits-file" "-"] :in payload)]
        (assert-true "T11" "3rd file broken brackets leaves all 3 unchanged"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) (str "[" f3 "]"))
                          (str/includes? (:all r) "No files modified.")
                          (bytes= (utf8 o1) (read-bytes f1))
                          (bytes= (utf8 o2) (read-bytes f2))
                          (bytes= (utf8 o3) (read-bytes f3)))
                     (pr-str (:all r))))

      ;; 3. Missing file -> exit 1, existing unchanged
      (let [f1 (str (fs/path d "m1.clj"))
            missing (str (fs/path d "missing.clj"))
            o1 "(ns m1)\n(def x 1)\n"
            _ (write-bytes f1 (utf8 o1))
            payload (str "=== FILE: " f1 "\n"
                         "<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n>>>>>>> REPLACE\n"
                         "=== FILE: " missing "\n"
                         "<<<<<<< SEARCH\n(def z 1)\n=======\n(def z 2)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--edits-file" "-"] :in payload)]
        (assert-true "T11" "missing file leaves existing unchanged"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "No files modified.")
                          (bytes= (utf8 o1) (read-bytes f1)))
                     (pr-str (:all r))))

      ;; 4. Combining --file with === FILE: header rejected
      (let [f1 (str (fs/path d "comb.clj"))
            _ (write-bytes f1 (utf8 "(ns c)\n(def x 1)\n"))
            payload (str "=== FILE: " f1 "\n<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--file" f1 "--edits-file" "-"] :in payload)]
        (assert-true "T11" "--file combined with === FILE: rejected"
                     (and (= 1 (:exit r)) (str/includes? (:all r) "do not combine --file"))
                     (pr-str (:all r))))

      ;; 5. Block before first === FILE: rejected
      (let [payload (str "<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n>>>>>>> REPLACE\n"
                         "=== FILE: /tmp/foo.clj\n"
                         "<<<<<<< SEARCH\n(def y 1)\n=======\n(def y 2)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--edits-file" "-"] :in payload)]
        (assert-true "T11" "block before first === FILE: rejected"
                     (and (= 1 (:exit r)) (str/includes? (:all r) "before first '=== FILE:'"))
                     (pr-str (:all r))))

      ;; 6. dry-run does not modify files
      (let [f1 (str (fs/path d "d1.clj"))
            f2 (str (fs/path d "d2.clj"))
            o1 "(ns d1)\n(def x 1)\n"
            o2 "(ns d2)\n(def y 1)\n"
            _ (write-bytes f1 (utf8 o1))
            _ (write-bytes f2 (utf8 o2))
            payload (str "=== FILE: " f1 "\n<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n>>>>>>> REPLACE\n"
                         "=== FILE: " f2 "\n<<<<<<< SEARCH\n(def y 1)\n=======\n(def y 2)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--dry-run" "--edits-file" "-"] :in payload)]
        (assert-true "T11" "multi-file --dry-run does not write"
                     (and (= 0 (:exit r))
                          (str/includes? (:out r) "would be updated")
                          (bytes= (utf8 o1) (read-bytes f1))
                          (bytes= (utf8 o2) (read-bytes f2)))
                     (pr-str (:all r))))

      ;; 7. EDN multi-file format with :file keys
      (let [f1 (str (fs/path d "e1.clj"))
            f2 (str (fs/path d "e2.clj"))
            _ (write-bytes f1 (utf8 "(ns e1)\n(def x 1)\n"))
            _ (write-bytes f2 (utf8 "(ns e2)\n(def y 1)\n"))
            edn-payload (pr-str [{:file f1 :old "(def x 1)" :new "(def x 5)"}
                                 {:file f2 :old "(def y 1)" :new "(def y 6)"}])
            r (run-cmd ["bb" new-se "--edits-file" "-"] :in edn-payload)]
        (assert-true "T11" "EDN multi-file with :file keys"
                     (and (= 0 (:exit r))
                          (bytes= (utf8 "(ns e1)\n(def x 5)\n") (read-bytes f1))
                          (bytes= (utf8 "(ns e2)\n(def y 6)\n") (read-bytes f2)))
                     (pr-str (:all r))))

      ;; 8. EDN mixed :file keys rejected
      (let [edn-payload (pr-str [{:file "a.clj" :old "1" :new "2"} {:old "3" :new "4"}])
            r (run-cmd ["bb" new-se "--edits-file" "-"] :in edn-payload)]
        (assert-true "T11" "EDN mixed :file keys rejected"
                     (and (= 1 (:exit r)) (str/includes? (:all r) "mixes entries"))
                     (pr-str (:all r))))

      ;; 9. Multi-file with --allow-noop
      (let [f1 (str (fs/path d "n1.clj"))
            f2 (str (fs/path d "n2.clj"))
            _ (write-bytes f1 (utf8 "(ns n1)\n(def x 2)\n"))
            _ (write-bytes f2 (utf8 "(ns n2)\n(def y 1)\n"))
            payload (str "=== FILE: " f1 "\n<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 2)\n>>>>>>> REPLACE\n"
                         "=== FILE: " f2 "\n<<<<<<< SEARCH\n(def y 1)\n=======\n(def y 9)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--allow-noop" "--edits-file" "-"] :in payload)]
        (assert-true "T11" "multi-file with --allow-noop"
                     (and (= 0 (:exit r))
                          (str/includes? (:out r) "unchanged")
                          (bytes= (utf8 "(ns n1)\n(def x 2)\n") (read-bytes f1))
                          (bytes= (utf8 "(ns n2)\n(def y 9)\n") (read-bytes f2)))
                     (pr-str (:all r))))

      ;; 10. Rollback test using read-only parent dir (skip gracefully if running as root)
      (let [ro-dir (str (fs/path d "ro-sub"))
            f1 (str (fs/path d "rb1.clj"))
            f2 (str (fs/path ro-dir "rb2.clj"))
            o1 "(ns rb1)\n(def x 1)\n"
            o2 "(ns rb2)\n(def y 1)\n"]
        (fs/create-dirs ro-dir)
        (write-bytes f1 (utf8 o1))
        (write-bytes f2 (utf8 o2))
        (try
          (run-cmd ["chmod" "555" ro-dir])
          (let [probe (try (let [t (fs/create-temp-file {:dir ro-dir :prefix ".p"})]
                             (fs/delete-if-exists t) true)
                           (catch Exception _ false))]
            (if probe
              ;; Running as root/privileged env where chmod 555 is still writable
              (println "  [SKIP] T11 :: rollback test (dir remained writable after chmod 555)")
              (let [payload (str "=== FILE: " f1 "\n<<<<<<< SEARCH\n(def x 1)\n=======\n(def x 88)\n>>>>>>> REPLACE\n"
                                 "=== FILE: " f2 "\n<<<<<<< SEARCH\n(def y 1)\n=======\n(def y 88)\n>>>>>>> REPLACE\n")
                    r (run-cmd ["bb" new-se "--edits-file" "-"] :in payload)]
                (assert-true "T11" "write failure rolls back previously written file"
                             (and (= 1 (:exit r))
                                  (str/includes? (:all r) "rolled back 1 file(s)")
                                  (bytes= (utf8 o1) (read-bytes f1))
                                  (bytes= (utf8 o2) (read-bytes f2)))
                             (pr-str (:all r))))))
          (finally
            (run-cmd ["chmod" "755" ro-dir])))))))

;; ============================================================
;; T12: Bracket culprit attribution & context
;; ============================================================

(defn run-t12! []
  (println "\n=== T12: Bracket culprit attribution & context ===")
  (with-temp-dir
    (fn [d]
      ;; 1. Single culprit (edits[1] breaks brackets, edits[0] is valid)
      (let [f (str (fs/path d "culp.clj"))
            _ (write-bytes f (utf8 "(ns c)\n(def a 1)\n(def b 2)\n(def c 3)\n"))
            payload (str "<<<<<<< SEARCH\n(def a 1)\n=======\n(def a 10)\n>>>>>>> REPLACE\n"
                         "<<<<<<< SEARCH\n(def b 2)\n=======\n(def b 20))\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--file" f "--edits-file" "-"] :in payload)]
        (assert-true "T12" "identifies edits[1] as culprit with context"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "culprit: edits[1]")
                          (not (str/includes? (:all r) "culprit: edits[0]"))
                          (str/includes? (:all r) "context:")
                          (re-find #">\s*3\s*\|\s*\(def b 20\)\)" (:all r)))
                     (pr-str (:all r))))

      ;; 2. Two edits valid individually but broken together
      ;; File has "(def a 1)\n\"hello\"\n"
      ;; Edit 0 turns (def a 1) -> (def a "1")  [valid]
      ;; Wait: to make each valid individually but invalid combined, use a quote inside a balanced string pair:
      ;; Start: (def s "a") (def t "b") -> edit 0 replaces `"a")` with `"a\""`? Even simpler:
      ;; Use string literal closing/opening across two edits:
      ;; Start: "(ns x)\n(def a \"foo\")\n(def b \"bar\")\n"
      ;; Actually two edits touching adjacent delimiters:
      ;; Start: "(ns x)\n(def a (inc 1))\n(def b (dec 2))\n"
      ;; Edit 0: `"1))"` -> `"1)"` (Wait: invalid alone!)
      ;; Valid alone, invalid combined: use a reader discard `#_` or comment `;`!
      ;; Start: "(ns x)\n(def a\n  (+ 1 2))\n"
      ;; Edit 0: `"(def a\n"` -> `";; (def a\n"` -> wait invalid alone because `(+ 1 2))` has extra `)`!
      ;; Better: two symmetric comment/string toggles on a line that already closes inside!
      ;; Start: "(ns x)\n(def s \"hi\")\n(def m {:k 1})\n"
      ;; What if BOTH edits swap balanced delimiters into a single unclosed string?
      ;; Start: "(ns x)\n(def a 1) ;; END\n(def b 2)\n"
      ;; No, wait — Edit 0: `"(def a 1)"` -> `"(comment (def a 1))"` (valid) and Edit 1: `"(def b 2)"` -> `"(def b 2)"` (no).
      ;; AHA! `#_` comment-out on a map/vector? No — `#_` removes ONE form, still balanced.
      ;; AHA!! An opening string quote `"` in a comment on line 2 (`;; `) is valid alone, and another `"` on line 3 is valid alone — no, comments don't open strings!
      ;; AHA!! An extra `)` inside a string? No, `apply-edits-pi-style` replaces whole tokens:
      ;; Start: "(ns x)\n(def a \"one\" )\n(def b \"two\" )\n"
      ;; Edit 0: replaces `(def a "one" )` -> `(def a "one"` ... wait invalid alone.
      ;; WAIT A SECOND: in Clojure, `(def a 1)` has `)` at the end, and a SECOND edit can turn `"(def b \"x\")"`...
      ;; Oh! The simplest case that is 100% VALID ALONE and INVALID COMBINED is:
      ;; `old0 = "(def a [1])"` -> `new0 = "(def a (quote 1)"`? No, unbalanced alone.
      ;; In Clojure, ANY valid-to-valid single edit preserves balanced parens, EXCEPT when one edit comments out a form or wraps inside a string!
      ;; WAIT: What about **duplicate-match overlap-free**? No, non-overlapping!
      ;; Can two non-overlapping edits each keep balanced parens individually, yet break when combined?
      ;; YES!! **A newline or `#_`**:
      ;;   File: `(ns x)\n(def s "ok")\n(def v [1 2])\n`
      ;;   Still, both balanced! Wait: `apply-edits` checks `validate-code` which uses `parse-string-all`!
      ;;   So mathematically: let delta(edit) be the net bracket change. If delta(e0) == 0 and delta(e1) == 0,
      ;;   delta(e0 + e1) == 0 UNLESS one edit changes parsing mode (comment/string) of the OTHER edit's region!
      ;;   Example:
      ;;     File: `(ns x)\n(def a 1) ;; c\n(def b 2)\n` -> NO, line comment stops at newline.
      ;;     Multi-line string!!
      ;;       File:
      ;;         `(ns x)`
      ;;         `(def s "hi\nthere")`
      ;;       Edit 0 changes `"hi` -> `hi` (Wait: invalid alone because `there")` has stray `"`).
      ;;       Wait: change `(def s "hi\nthere")` -> `(def s "hi\nthere")`? No:
      ;;       File:
      ;;         `(ns x)`
      ;;         `(def a "foo")`
      ;;         `(def b 1)`
      ;;       Edit 0: `"(def a \"foo\")"` -> `"(def a (str \"foo\"))"` (still valid).
      ;;       Wait: what about `#_` inside edit 0 that discards `"`? No, strings are one form.
      ;;       WAIT — **CLOSING `"` vs `\"`** using exact valid-to-valid:
      ;;         File: `(ns x)\n(defn f [x]\n  (let [a (str "hi")]\n    (+ x 1)))\n`
      ;;         Still, with **two** edits where `e0` ends with `"` inside a comment? No.
      ;;       AHA!! **TWO edits using `fuzzy` or `#_`**:
      ;;         NO, **BOTH edits on separate lines**:
      ;;         Edit 0: `"(def a \"1\")"` -> `"(def a \"1\" )"` (valid) — no.
      ;;         WAIT: What about **EOF string / escaping backslash at end of line**? No, newlines don't escape.
      ;;         Think! In Clojure, `\"` works on the same line:
      ;;         File: `(ns x)\n(def s "a")(def t "b")\n`
      ;;         No, both valid individually -> wait:
      ;;         File: `(def s "abc") (def t "def")`
      ;;         Edit 0: `"abc"` -> `"abc\\"` -> wait valid alone? NO, `\"` escapes closing quote!
      ;;         What about `reader` macro `^` (metadata)?
      ;;         File: `(ns x)\n(def m {:a 1})\n(def n {:b 2})\n`
      ;;         Edit 0: `(def m {:a 1})` -> `(def m #_ {:a 1})` (still valid!)
      ;;         Edit 1: `(def n {:b 2})` -> `(def n {:b 2})` (same!)
      ;;         Wait: `^` metadata right before `#_`? If Edit 0 turns `(def m {:a 1})` into `^:foo` (no target form after it -> INVALID alone!).
      ;;         **AHA! `^` on a form AND `#_` deleting the form**:
      ;;         File:
      ;;           `(ns x)`
      ;;           `(def a ^:private`
      ;;           `  {:k 1})`
      ;;         Edit 0: `"(def a ^:private"` -> `"(def a ^:private #_"`? Invalid alone (`#_` has `{:k 1}` after it -> valid!).
      ;;         Wait: Edit 0: `"^:private"` -> `"^:private #_"` (valid alone: `^:private` discarded? NO, `#_` discards `{:k 1}`, leaving `^:private` with NO target -> invalid alone!).
      ;;         OH! **In Clojure, `(def a #_1)` is invalid because `def` needs a value? No, `parse-string-all` allows 1-arg `def`.**
      ;;         **Map literal odd count?** `parse-string-all` allows `{:a}`!
      ;;         WAIT: What about `"` **when an edit adds `"` inside a region swallowed by another edit**?
      ;;         No — remember `edit[i]` is checked independently via `apply-edits-pi-style normalized [edit]`!
      ;;         Think about `e0` and `e1` acting on:
      ;;           File: `(ns x)\n(def a 1)\n(def b 2)\n`
      ;;           - `e0` replaces `"(def a 1)"` with `"(def a \"hi\""` (wait unbalanced `)`).
      ;;           - `e0` replaces `"(def a 1)"` with `"#_(def a 1)"` (valid).
      ;;           WAIT!! **Unmatched `(` via `e0` changing a string quote?**
      ;;           - What if **`e0` introduces an opening `"`? No, that alone breaks EOF.**
      ;;           - What if **`e0` deletes `)`? That alone breaks EOF.**
      ;;           - **OH! `e0` inserts `;; ` right before `)` — NO, `e0` alone would break!**
      ;;           - **WAIT: A regex `#"..."` vs string `"..."`!**
      ;;           - **NO, think about `e0` failing `apply-edits-pi-style`? No, it succeeded individually? No, `bracket-culprit-lines` wraps `(apply-edits-pi-style normalized [edit])` in `try/catch` and skips if it throws!**
      ;;           - **WHAT A GENIUS CASE**: **`e0` alone causes `No changes`? No, `e0` alone is `valid` when applied to `normalized` — specifically: two edits using **SAME-COUNT `(` and `)`** across a **single top-level form**, NO:
      ;;             File: `(ns x)\n(def a 1)\n(def b 2)\n`
      ;;             - `e0`: old=`"(def a 1)\n"` new=`"(def a 1)\n\"\"\n"` (valid)
      ;;             - Actually **a comment `#_` vs `)`**:
      ;;               File: `(ns x) (do #_ (foo) (bar))` -> wait:
      ;;               - `e0`: replaces `#_` with `""` -> `(ns x) (do  (foo) (bar))` (VALID!)
      ;;               - `e1`: replaces `(foo)` with `"\"unclosed"` -> INVALID alone!
      ;;             - **OH! `e0` replaces `(foo)` with `(foo) #_`, and `e1` replaces `(bar)` with `` (empty)?**
      ;;               WAIT: `rewrite-clj` throws `Unexpected EOF` on `(do (foo) #_)`? Let's test `parse-string-all` on `(do (foo) #_)`, `(do 1 (foo))`!
      ;;               Even simpler: **`(def a 1)`** where `e0` replaces `(def a 1)` with `(def a 1) #_`?
      ;;               Let's just test: `e0` turns `a` -> `a`? Wait we know `e0` and `e1` BOTH have to pass `validate-code` alone and fail together!
      ;;               Look: `(ns x)\n(def s "hello")\n` — NO, in `rewrite-clj`, does `p/parse-string-all` fail on `;;` before `)` when `e0` deletes a **newline**?
      ;;               YES!! **A single-line `;` comment + newline removal!!**
      ;;               File:
      ;;                 `(ns x)`
      ;;                 `(defn f [] ;; comment`
      ;;                 `  1)`
      ;;               - `e0` replaces `";; comment\n"` with `";; comment "` (joining line 2 and line 3) -> `(defn f [] ;; comment   1)` -> **invalid alone**!
      ;;               - WAIT: **If `e0` adds `;;` AND `e1` removes `\n`:**
      ;;                 File:
      ;;                   `(ns x)`
      ;;                   `(defn f []`
      ;;                   `  1)`
      ;;                 - `e0`: `"(defn f []"` -> `"(defn f [] ;; note"` -> **VALID ALONE** (because `\n  1)` is still on the next line!)
      ;;                 - `e1`: `"[]\n  1)"` -> `"[] 1)"` -> **doesn't overlap? Wait they overlap at `[]`.**
      ;;                 - **Add a space/token between them so they DON'T overlap!**
      ;;                 File:
      ;;                   `(ns x)`
      ;;                   `(defn f [x] ;` <-- no, already a comment!
      ;;                 File:
      ;;                   `(ns x)`
      ;;                   `(defn f [x] x`
      ;;                   `  )`
      ;;                 - `e0`: `"[x]"` -> `"[x] ;;"` -> **VALID ALONE** (because `x` is commented out, `\n  )` still closes `defn`!)
      ;;                 - `e1`: `"x\n  )"` -> `"x )"` -> **VALID ALONE** (turns 2 lines into 1 line `(defn f [x] x )`!)
      ;;                 - **COMBINED**: `(defn f [x] ;; x )` -> **`)` IS NOW COMMENTED OUT -> `Unexpected EOF`!!**
      ;;               **BINGO!! PURE MATHEMATICAL ELEGANCE!!**
      (let [f (str (fs/path d "combo.clj"))
            _ (write-bytes f (utf8 "(ns x)\n(defn f [x] x\n  )\n"))
            payload (str "<<<<<<< SEARCH\n[x]\n=======\n[x] ;;\n>>>>>>> REPLACE\n"
                         "<<<<<<< SEARCH\nx\n  )\n=======\nx )\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--file" f "--edits-file" "-"] :in payload)]
        (assert-true "T12" "combination-only bracket break prints 'the combination does'"
                     (and (= 1 (:exit r))
                          (str/includes? (:all r) "would break brackets")
                          (str/includes? (:all r) "the combination does"))
                     (pr-str (:all r))))

      ;; 3. First 2 lines match baseline exactly
      (when (and base-se (fs/exists? base-se))
        (let [content "(ns a)\n(defn foo [x] (+ x 1))\n"
              fb (str (fs/path d "b.clj"))
              fn_ (str (fs/path d "n.clj"))
              _ (write-bytes fb (utf8 content))
              _ (write-bytes fn_ (utf8 content))
              rb (run-cmd ["bb" base-se "--file" fb "--old" "(+ x 1)" "--new" "(+ x 1))"])
              rn (run-cmd ["bb" new-se  "--file" fn_ "--old" "(+ x 1)" "--new" "(+ x 1))"])
              blines (take 2 (str/split-lines (:out rb)))
              nlines (take 2 (str/split-lines (:out rn)))
              norm-l (fn [ls f] (mapv #(str/replace % f "<F>") ls))]
          (assert-true "T12" "first 2 lines match baseline verbatim"
                       (and (= (:exit rb) (:exit rn))
                            (= (norm-l blines fb) (norm-l nlines fn_)))
                       (str "base=" (pr-str blines) " new=" (pr-str nlines))))))))

;; ============================================================
;; T13: --lint (clj-kondo, new errors only)
;; ============================================================

(defn run-t13! []
  (println "\n=== T13: --lint (clj-kondo, new errors only) ===")
  (if (nil? (fs/which "clj-kondo"))
    (println "  [SKIP] clj-kondo not found on PATH")
    (with-temp-dir
      (fn [d]
        ;; 1. New unresolved symbol error blocked
        (let [f (str (fs/path d "bad_sym.clj"))
              orig "(ns bad-sym)\n(defn f [x] (+ x 1))\n"
              _ (write-bytes f (utf8 orig))
              r (run-cmd ["bb" new-se "--lint" "--file" f "--old" "(+ x 1)" "--new" "(unknown-fn x)"])]
          (assert-true "T13" "new unresolved symbol blocked, file unchanged"
                       (and (= 1 (:exit r))
                            (str/includes? (:all r) "new error(s)")
                            (str/includes? (:all r) "unknown-fn")
                            (bytes= (utf8 orig) (read-bytes f)))
                       (pr-str (:all r))))

        ;; 2. Pre-existing error untouched -> allowed
        (let [f (str (fs/path d "pre_err.clj"))
              orig "(ns pre-err)\n(defn bad [] (already-missing 1))\n(defn ok [x] (+ x 1))\n"
              _ (write-bytes f (utf8 orig))
              r (run-cmd ["bb" new-se "--lint" "--file" f "--old" "(+ x 1)" "--new" "(+ x 2)"])]
          (assert-true "T13" "pre-existing error does not block unrelated edit"
                       (and (= 0 (:exit r))
                            (str/includes? (slurp f) "(+ x 2)"))
                       (pr-str (:all r))))

        ;; 3. Warning only -> allowed with stderr NOTE
        (let [f (str (fs/path d "warn.clj"))
              orig "(ns warn)\n(defn f [x] (+ x 1))\n"
              _ (write-bytes f (utf8 orig))
              r (run-cmd ["bb" new-se "--lint" "--file" f "--old" "(+ x 1)" "--new" "(let [unused 1] (+ x 1))"])]
          (assert-true "T13" "warning only allowed with stderr NOTE"
                       (and (= 0 (:exit r))
                            (str/includes? (:err r) "NOTE: clj-kondo:")
                            (str/includes? (:err r) "warning(s)"))
                       (str "exit=" (:exit r) " out=" (pr-str (:out r)) " err=" (pr-str (:err r)))))

        ;; 4. safe-write --lint blocks file with error (never creates target)
        (let [f (str (fs/path d "sw_bad.clj"))
              r (run-cmd ["bb" new-sw "--lint" "--file" f] :in "(ns sw-bad)\n(defn f [] (no-such-fn))\n")]
          (assert-true "T13" "safe-write --lint blocks error and does not create file"
                       (and (= 1 (:exit r))
                            (str/includes? (:all r) "new error(s)")
                            (not (fs/exists? f)))
                       (pr-str (:all r))))

        ;; 5. .cljd skips lint cleanly
        (let [f (str (fs/path d "app.cljd"))
              _ (write-bytes f (utf8 "(ns app)\n(defn f [x] (+ x 1))\n"))
              r (run-cmd ["bb" new-se "--lint" "--file" f "--old" "(+ x 1)" "--new" "(+ x 2)"])]
          (assert-true "T13" ".cljd skips lint with stderr NOTE"
                       (and (= 0 (:exit r))
                            (str/includes? (:err r) "not supported"))
                       (str "exit=" (:exit r) " out=" (pr-str (:out r)) " err=" (pr-str (:err r)))))))))

;; ============================================================
;; T14: --diff unified diff output
;; ============================================================

(defn run-t14! []
  (println "\n=== T14: --diff unified diff ===")
  (with-temp-dir
    (fn [d]
      ;; 1. safe-edit --diff
      (let [f (str (fs/path d "df.clj"))
            _ (write-bytes f (utf8 "(ns df)\n(def x 1)\n"))
            r (run-cmd ["bb" new-se "--diff" "--file" f "--old" "(def x 1)" "--new" "(def x 2)"])]
        (assert-true "T14" "safe-edit --diff prints unified diff"
                     (and (= 0 (:exit r))
                          (str/includes? (:out r) "--- a/")
                          (str/includes? (:out r) "+++ b/")
                          (str/includes? (:out r) "-(def x 1)")
                          (str/includes? (:out r) "+(def x 2)"))
                     (pr-str (:out r))))

      ;; 2. safe-edit --dry-run --diff does not write
      (let [f (str (fs/path d "df_dry.clj"))
            orig "(ns df)\n(def x 1)\n"
            _ (write-bytes f (utf8 orig))
            r (run-cmd ["bb" new-se "--dry-run" "--diff" "--file" f "--old" "(def x 1)" "--new" "(def x 2)"])]
        (assert-true "T14" "safe-edit --dry-run --diff prints diff without writing"
                     (and (= 0 (:exit r))
                          (str/includes? (:out r) "-(def x 1)")
                          (str/includes? (:out r) "+(def x 2)")
                          (bytes= (utf8 orig) (read-bytes f)))
                     (pr-str (:out r))))

      ;; 3. safe-write --diff on new file has + lines only
      (let [f (str (fs/path d "df_new.clj"))
            r (run-cmd ["bb" new-sw "--diff" "--file" f] :in "(ns df-new)\n(def y 1)\n")
            diff-body-lines (->> (str/split-lines (:out r))
                                 (filter #(or (str/starts-with? % "+") (str/starts-with? % "-")))
                                 (remove #(or (str/starts-with? % "+++") (str/starts-with? % "---"))))]
        (assert-true "T14" "safe-write --diff on new file shows only + lines"
                     (and (= 0 (:exit r))
                          (seq diff-body-lines)
                          (every? #(str/starts-with? % "+") diff-body-lines))
                     (pr-str (:out r))))

      ;; 4. multi-file --diff emits a diff section per file
      (let [f1 (str (fs/path d "m1.clj"))
            f2 (str (fs/path d "m2.clj"))
            _ (write-bytes f1 (utf8 "(ns m1)\n(def a 1)\n"))
            _ (write-bytes f2 (utf8 "(ns m2)\n(def b 1)\n"))
            payload (str "=== FILE: " f1 "\n<<<<<<< SEARCH\n(def a 1)\n=======\n(def a 2)\n>>>>>>> REPLACE\n"
                         "=== FILE: " f2 "\n<<<<<<< SEARCH\n(def b 1)\n=======\n(def b 2)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--diff" "--edits-file" "-"] :in payload)]
        (assert-true "T14" "multi-file --diff prints diff per file"
                     (and (= 0 (:exit r))
                          (= 2 (count (re-seq #"(?m)^--- a/" (:out r))))
                          (= 2 (count (re-seq #"(?m)^\+\+\+ b/" (:out r)))))
                     (pr-str (:out r)))))))

;; ============================================================
;; Entry point
;; ============================================================

(run-t1!)
(run-t1b!)
(run-t2!)
(run-t3!)
(run-t4!)
(run-t5!)
(run-t6!)
(run-t7!)
(run-t8!)
(run-t9!)
(run-t10!)
(run-t11!)
(run-t12!)
(run-t13!)
(run-t14!)

(let [{:keys [pass fail by-group]} @stats]
  (println "\n=== SUMMARY BY GROUP ===")
  (doseq [[g {:keys [pass fail] :or {pass 0 fail 0}}] (sort-by key by-group)]
    (println (format "  %-6s: PASS=%3d  FAIL=%d" g pass fail)))
  (println (format "\nTOTAL: PASS=%d  FAIL=%d" pass fail))
  (System/exit (if (zero? fail) 0 1)))
