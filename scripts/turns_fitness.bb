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

usage: bb turns_fitness.bb [versions-file]   default /tmp/allversions.txt
versions file lines: tag|epoch-seconds"

(require '[clojure.edn :as edn]
         '[babashka.fs :as fs]
         '[clojure.string :as str])

(def sessions-dir "/Users/moe/theseus/state/sessions")
(def plans-dir "/Users/moe/theseus/state/plans")

(defn nm [k] (when (keyword? k) (name k)))

(defn dbl [x] (when (number? x) (double x)))

(defn sum [xs] (reduce + 0 xs))

(defn load-windows [path]
  (->> (str/split-lines (slurp path))
       (remove str/blank?)
       (map (fn [l]
              (let [p (str/split l #"\|")]
                {:tag (first p) :from (* 1000.0 (Double/parseDouble (second p)))})))
       (sort-by :from)))

(defn turn-row [t]
  (let [names (mapv :tool/name (:tool/requests t))
        prov (:turn/provenance t)
        rot (:rot (:context/telemetry t))
        bust (:cache/prefix-changes t)]
    {:tms (:turn/started-at-ms t)
     :calls (count names)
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

(defn row-line [tag a steps]
  (let [n (:n a)]
    (format "%-10s %4d %5d %5s %5s %4s %5d %5s %4d %4d %4d %4d"
            tag n (:calls a) (f1 (r (:calls a) n))
            (f1 (rate (:ver a) n)) (f1 (rate (:fail a) n))
            ;; fail printed as a percentage string, not an int
            steps
            (if (pos? steps) (f1 (double (/ n steps))) "-")
            (:wf a) (:spawn a) (:edit a) (:halt a) (:bust a))))

(defn -main []
  (let [vpath (or (first *command-line-args*) "/tmp/allversions.txt")
        all-windows (load-windows vpath)
        nlimit (let [s (second *command-line-args*)] (if s (Integer/parseInt s) 30))
        windows (take-last nlimit all-windows)
        turns (collect-turns)
        stamps (step-stamps)
        lo (or (:from (first windows)) 0)]
    (println "turns" (count turns) "| step stamps" (count stamps) "| windows" (count windows))
    (println)
    (println (format "%-10s %4s %5s %5s %5s %4s %5s %5s %4s %4s %4s %4s"
                     "version" "turn" "call" "c/t" "ver%" "fail" "step" "t/st" "wf" "spwn" "edit" "halt"))
    (doseq [[i w] (map-indexed vector windows)]
      (let [to (:from (nth windows (inc i) nil))
            to (if (nil? to) Double/POSITIVE_INFINITY to)
            rows (filterv #(and (>= (:tms %) (:from w)) (< (:tms %) to)) turns)
            st (count (filterv #(and (>= % (:from w)) (< % to)) stamps))]
        (when (or (seq rows) (pos? st))
          (println (row-line (:tag w) (agg rows) st)))))
    (let [a (agg turns)
          pre (count (filterv #(< (:tms %) lo) turns))]
      (println)
      (println (str "TOTAL turns " (:n a) " | calls " (:calls a)
                    " | verified " (:ver a) " | failed " (:fail a)
                    " | spawn_subagent " (:spawn a) " | run_workflow " (:wf a)
                    " | halted " (:halt a)
                    " | dup-penalty " (f1 (:dup a))
                    " | err-penalty " (f1 (:errp a))))
      (println "turns before first tag window:" pre))
    0))

(-main)
