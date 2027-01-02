#!/usr/bin/env bb
"turns_fitness.bb — objective function for the turns-per-step hill climb (bk-3ea3).

The ledgers in ~/theseus/state/sessions/*.edn are the source of truth: one
vector of turn maps per session. Each turn carries :turn/started-at-ms,
:tool/requests, :tool/results, :turn/provenance {:turn/outcome ...},
:turn/progress-halted? and :context/telemetry. NOTE: :turn/ok is NOT the
outcome (nil or false on all 550 turns); outcome lives under provenance.

Two numbers drive the climb, both computed INSIDE each release window so the
~2h release cadence cannot be mistaken for a version's quality:

  t/step  turns per completed plan step       (minimise)
  ver%    share of turns ending :verified     (maxise)

Cost columns explain them: calls/turn, run_workflow vs spawn_subagent mix,
guard-halted turns, and prompt-cache prefix busts.

Every window is CLOSED. The newest one ends at an explicit as-of epoch (3rd
argument, default = now) instead of +Infinity. An open newest window swallows
every release tagged after it, so the same file and the same command disagreed
with each other run to run: v2.128.0 printed 18 turns / 86 calls / c/t 4.8 /
t/st 3.0 in the archived report and 155 / 1435 / 9.3 / 0.8 on the next re-run,
with 13 later releases folded into it. The as-of is echoed in the header and a
still-open newest window is starred, so a partial row cannot be quoted as a
measurement.

usage: bb turns_fitness.bb [versions-file] [windows] [as-of]
       versions-file: tag|epoch-seconds lines (default /tmp/allversions.txt),
                      or - to read the release axis straight from git tags
       as-of:         epoch-seconds or ISO-8601 instant, default now
       bb turns_fitness.bb --selftest"

(require '[clojure.edn :as edn]
         '[babashka.fs :as fs]
         '[clojure.string :as str]
         '[babashka.process :refer [sh]])

(def sessions-dir "/Users/moe/theseus/state/sessions")
(def plans-dir "/Users/moe/theseus/state/plans")
(def repo-dir "/Users/moe/theseus/theseus")

(defn nm [k] (when (keyword? k) (name k)))

(defn dbl [x] (when (number? x) (double x)))

(defn sum [xs] (reduce + 0 xs))

(defn- parse-window-line [l]
  "One parser for both separators: the archived dump uses tag|epoch and git's
   --format emits the same, but hand-written scratch files use a space. Carrying
   two dialects is what let the two drift."
  (let [p (str/split (str/trim l) #"[|\s]+")]
    (when (and (first p) (second p))
      (try
        {:tag (first p) :from (* 1000.0 (Double/parseDouble (second p)))}
        (catch Exception _ nil)))))

(defn windows-from-lines
  "Release windows from tag|epoch or tag<space>epoch lines, oldest first."
  [lines]
  (->> lines
       (remove str/blank?)
       (keep parse-window-line)
       (sort-by :from)))

(defn windows-from-git
  "The release axis straight from git, so the versions file cannot quietly go
   stale behind the repo -- the archived dump stopped at v2.128.0, 13 tags back."
  []
  (let [p (sh {:dir repo-dir :out :string}
              "git" "tag" "--list" "v2.*"
              "--format=%(refname:lstrip=2)|%(creatordate:unix)")]
    (windows-from-lines (str/split-lines (:out (deref p))))))

(defn windows-with-bounds
  "Give every window a finite :to. The newest closes at as-of, never +Infinity:
   an open tail absorbs every release tagged after it, which is how one file
   printed 18 turns for v2.128.0 once and 155 on the next re-run."
  [ws as-of]
  (when (seq ws)
    (mapv (fn [w to] (assoc w :to to))
          ws
          (concat (map :from (rest ws)) [as-of]))))

(defn as-of-ms
  "Pin the table's right edge: epoch-seconds, epoch-ms, an ISO-8601 instant, or
   nil for now. Always returns epoch-ms as a double."
  [s]
  (cond
    (nil? s) (double (System/currentTimeMillis))
    (number? s) (double (if (< (double s) 1e11) (* 1000.0 (double s)) (double s)))
    (re-matches #"\d{9,16}" s) (as-of-ms (Double/parseDouble s))
    :else
    (try
      (double (.toEpochMilli (java.time.Instant/parse s)))
      (catch Exception e
        (println "FAIL: unparseable as-of:" s "--" (ex-message e))
        (System/exit 1)))))

(defn iso [ms]
  (when (number? ms)
    (.toString (java.time.Instant/ofEpochMilli (long ms)))))

(defn load-windows [path]
  (windows-from-lines (str/split-lines (slurp path))))

(defn turn-row [t]
  ;; bd-3c5a: :tool/results is the round source. Session compaction
  ;; (session/slim-old-turn) drops :tool/requests and keeps :tool/results, so
  ;; counting calls from requests reports ZERO calls for a compacted turn and
  ;; the window understates the work that actually happened.
  (let [reqs (vec (or (:tool/requests t) []))
        res (vec (or (:tool/results t) []))
        names (if (seq reqs) (mapv :tool/name reqs) (mapv :tool/name res))
        prov (:turn/provenance t)
        rot (:rot (:context/telemetry t))
        bust (:cache/prefix-changes t)]
    {:tms (:turn/started-at-ms t)
     :calls (if (seq reqs) (count reqs) (count res))
     :errs (count (filterv #(= :error (:status %)) (:tool/results t)))
     :ver (= "verified" (nm (:turn/outcome prov)))
     :fail (= "failed" (nm (:turn/outcome prov)))
     :wf (count (filterv #(= "run_workflow" %) names))
     :spawn (count (filterv #(= "spawn_subagent" %) names))
     :edit (count (filterv #(contains? #{"edit_file" "write_file" "clj_edit"} %) names))
     :halt (boolean (:turn/progress-halted? t))
     :bust (if (number? bust) bust 0)
     :dup (or (dbl (get-in rot [:penalties :duplicates])) 0.0)
     :errp (or (dbl (get-in rot [:penalties :errors])) 0.0)}))

(defn collect-turns []
  (let [files (->> (file-seq (fs/file sessions-dir))
                   (filter #(and (fs/regular-file? %) (= (fs/extension %) "edn")))
                   (sort-by #(.getName %)))]
    (mapcat (fn [f]
              (try
                (let [xs (edn/read-string (slurp f))]
                  (when (sequential? xs)
                    (mapv turn-row (filterv #(and (map? %) (:turn/started-at-ms %)) xs))))
                (catch Exception e [])))
            files)))

(defn step-stamps []
  "Every completed plan step, as an epoch-ms stamp. Dedup by file name because
   state/plans/ and state/plans/archive/ carry duplicates of the same plan."
  (let [root (fs/file plans-dir)
        files (->> (concat (file-seq root) (file-seq (fs/file (fs/path root "archive"))))
                   (filter #(and (fs/regular-file? %) (= (fs/extension %) "edn")))
                   (sort-by #(.getName %))
                   (distinct))]
    (mapcat (fn [f]
              (try
                (let [p (edn/read-string (slurp f))]
                  (when (map? p)
                    (vec (keep #(when (number? (:completed-at %)) (:completed-at %)) (:steps p)))))
                (catch Exception e [])))
            files)))

(defn window-of [windows tms]
  (:tag (last (take-while #(>= tms (:from %)) windows))))

(defn rate [a b] (if (pos? b) (* 100.0 (double (/ a b))) -1.0))

(defn r [a b] (if (pos? b) (double (/ a b)) 0.0))

(defn f1 [x] (if (neg? x) "-" (format "%.1f" x)))

(defn agg [rows]
  {:n (count rows)
   :calls (sum (map :calls rows))
   :ver (count (filterv :ver rows))
   :fail (count (filterv :fail rows))
   :wf (sum (map :wf rows))
   :spawn (sum (map :spawn rows))
   :edit (sum (map :edit rows))
   :errs (sum (map :errs rows))
   :halt (count (filterv :halt rows))
   :bust (sum (map :bust rows))
   :dup (reduce + 0.0 (map :dup rows))
   :errp (reduce + 0.0 (map :errp rows))})

;; Named so --selftest can count the specifiers. A 12-column picture silently ate
;; the 13th argument (bust), and agg had already computed :errs that no column
;; ever printed -- a computed stat that never reaches the output is the same
;; defect as a fallback that prints a number it did not measure.
(def row-picture "%-11s %4d %5d %5s %5s %4s %5d %5s %4d %4d %4d %4d %4d %4d")
(def header-picture "%-11s %4s %5s %5s %5s %4s %5s %5s %4s %4s %4s %4s %4s %4s")

(defn row-line [tag a steps open?]
  (let [n (:n a)]
    ;; fail is printed as a percentage string, not an int
    (format row-picture
            (if open? (str tag "*") tag)
            n (:calls a) (f1 (r (:calls a) n))
            (f1 (rate (:ver a) n)) (f1 (rate (:fail a) n))
            steps
            (if (pos? steps) (f1 (double (/ n steps))) "-")
            (:wf a) (:spawn a) (:edit a) (:halt a) (:bust a) (:errs a))))

(defn self-test []
  "Determinism guard: the table's time axis must be pinned and closed."
  (let [ws (windows-from-lines ["v2.127.0 1000" "v2.128.0|2000" "v2.129.0 3000"])
        as-of 2500000.0
        kept (filterv #(< (:from %) as-of) ws)
        bounded (windows-with-bounds kept as-of)]
    (assert (= [1000000.0 2000000.0] (mapv :from bounded)) "windows sort by epoch")
    (assert (= [2000000.0 2500000.0] (mapv :to bounded))
            "the newest window closes at as-of, never at +Infinity")
    (assert (not-any? #(== (:to %) Double/POSITIVE_INFINITY) bounded) "no window stays open")
    (assert (= ["v2.127.0" "v2.128.0"] (mapv :tag bounded))
            "a release newer than as-of is not a window yet")
    (assert (= 1798577689000.0 (as-of-ms "1798577689")) "epoch-seconds parse")
    (assert (= 1798707600000.0 (as-of-ms "2026-12-31T09:00:00Z")) "ISO instants parse")
    (assert (pos? (as-of-ms nil)) "as-of defaults to now")
    (assert (empty? (filterv #(< (:from %) 999000.0) ws)) "as-of before every tag closes the table")
    (assert (= (count (re-seq #"%-?\d*[sdf]" row-picture))
               (count (re-seq #"%-?\d*[sdf]" header-picture)))
            "row and header format pictures stay in step (the bust column was eaten by drift)")
    (assert (= 14 (count (re-seq #"%-?\d*[sdf]" row-picture))) "every agg stat has a column")
    (let [compacted {:tool/results [{:tool/name "run_workflow" :status :ok}
                                    {:tool/name "run_workflow" :status :error}]}
          row (turn-row compacted)]
      (assert (= 2 (:calls row)) "a compacted turn still counts its calls")
      (assert (= 2 (:wf row)) "a compacted turn still counts its workflow calls")
      (assert (= 1 (:errs row)) "a compacted turn still counts its errors")
      (println "COMPACTED OK"))
    (println "selftest ok")
    0))

(defn -main []
  (if (some #{"--selftest"} *command-line-args*)
    (self-test)
    (let [args (vec *command-line-args*)
          pos (vec (remove #(str/starts-with? % "--") args))
          vpath (or (first pos) "/tmp/allversions.txt")
          nlimit (if-let [s (second pos)] (Integer/parseInt s) 30)
          as-of (as-of-ms (nth pos 2 nil))
          from-git? (or (= vpath "-") (some #{"--tags" "--from-tags"} args))
          all-windows (filterv #(< (:from %) as-of)
                               (if from-git? (windows-from-git) (load-windows vpath)))
          windows (take-last nlimit all-windows)
          bounded (windows-with-bounds windows as-of)
          turns (collect-turns)
          stamps (step-stamps)
          lo (or (:from (first windows)) 0)]
      (when (empty? bounded)
        (println "FAIL: no release window is open at as-of" (iso as-of))
        (System/exit 1))
      (println "turns" (count turns) "| step stamps" (count stamps)
               "| windows" (count bounded)
               "| as-of" (iso as-of) "(" (long (/ as-of 1000.0)) ")")
      (println)
      (println (format header-picture
                       "version" "turn" "call" "c/t" "ver%" "fail"
                       "step" "t/st" "wf" "spwn" "edit" "halt" "bust" "errs"))
      (doseq [[i w] (map-indexed vector bounded)]
        (let [rows (filterv #(and (>= (:tms %) (:from w)) (< (:tms %) (:to w))) turns)
              st (count (filterv #(and (>= % (:from w)) (< % (:to w))) stamps))]
          (println (row-line (:tag w) (agg rows) st (= i (dec (count bounded)))))))
      (let [a (agg turns)
            pre (count (filterv #(< (:tms %) lo) turns))]
        (println)
        (println (str "TOTAL turns " (:n a) " | calls " (:calls a)
                      " | verified " (:ver a) " | failed " (:fail a)
                      " | spawn_subagent " (:spawn a) " | run_workflow " (:wf a)
                      " | halted " (:halt a)
                      " | dup-penalty " (f1 (:dup a))
                      " | err-penalty " (f1 (:errp a))))
        (println "turns before first tag window:" pre)
        (println "* newest window is still open at as-of: partial, not a verdict"))
      0)))

(-main)
