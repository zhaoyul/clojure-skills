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

(require '[babashka.fs :as fs]
         '[babashka.process :refer [process]]
         '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def skill-dir (str (fs/parent (fs/parent (fs/absolutize *file*)))))
(def new-se    (str (fs/path skill-dir "scripts" "safe-edit.clj")))
(def new-sw    (str (fs/path skill-dir "scripts" "safe-write.clj")))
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
                         "<<<<<<< SEARCH\n(def b 2)\n=======\n(def b 20)\n>>>>>>> REPLACE\n")
            r (run-cmd ["bb" new-se "--file" f "--edits-file" "-"] :in payload)]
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
          sw-avg (bench "new safe-write --dry-run (stdin)"
                        ["bb" new-sw "--dry-run" "--file" "/tmp/bench-dummy.clj"]
                        :in sample-content)
          diff (- n-avg b-avg)]
      (println (format "  Delta (new - baseline): %+.1fms" diff))
      (assert-true "T6" "new safe-edit overhead <= 10ms vs baseline"
                   (<= diff 10.0)
                   (format "delta=%+.1fms" diff)))))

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

(let [{:keys [pass fail by-group]} @stats]
  (println "\n=== SUMMARY BY GROUP ===")
  (doseq [[g {:keys [pass fail] :or {pass 0 fail 0}}] (sort-by key by-group)]
    (println (format "  %-6s: PASS=%3d  FAIL=%d" g pass fail)))
  (println (format "\nTOTAL: PASS=%d  FAIL=%d" pass fail))
  (System/exit (if (zero? fail) 0 1)))
