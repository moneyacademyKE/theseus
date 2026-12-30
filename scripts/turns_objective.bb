(ns turns-objective
  "Windowed objective for the turns-per-step hill climb.

   One window = the last N session turns on disk, in turn order. Per window it
   reports rounds-per-turn, the bad-round rate, the waste taxonomy that names
   which seam to fix next, the verified outcome rate over turns that did real
   work, and one scalar fitness so two windows compare at a glance:

     fitness = (work-outcome-rate + 0.01) / (1 + rounds-per-turn)

   Usage:
     bb scripts/turns_objective.bb
     bb scripts/turns_objective.bb --window 300 --sessions DIR
     bb scripts/turns_objective.bb --window 100 --windows 3
     bb scripts/turns_objective.bb --selftest"
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.cli :as cli]
            [babashka.fs :as fs]))

(def default-sessions "/Users/moe/theseus/state/sessions")

(defn- bad? [res]
  (contains? #{:error :denied} (or (:status res) (:tool/status res))))

(defn- result-msg [res]
  (str (or (:error/message res) (:denial/reason res) "")))

(def ^:private lock-re #"(?i)codemode")
(def ^:private delim-re #"(?i)unclosed|mismatched delimiter|unexpected closing|workflow parse failed")
(def ^:private edit-re #"(?i)requires :path|old_text|old not found|no match|must be a non-empty|anchor")
(def ^:private script-re #"(?i)unable to resolve symbol|cannot call|no matching method|wrong number of args|sandbox denies")

(defn waste-class
  "Bucket one failed round into the class a seam can actually act on."
  [tool res]
  (let [m (result-msg res)]
    (cond
      (re-find lock-re m) :codemode-lock
      (re-find edit-re m) :edit-shape
      (and (= "run_workflow" tool) (re-find delim-re m)) :delimiter
      (and (= "run_workflow" tool) (re-find script-re m)) :script-api
      :else :other)))

(defn turn-rounds [t]
  (mapv (fn [q r] {:tool (:tool/name q) :res r :bad? (bad? r)})
        (or (:tool/requests t) []) (or (:tool/results t) [])))

(defn turn-outcome [t]
  (let [prov (:turn/provenance t)]
    (cond
      (true? (:turn/ok t)) :verified
      (= :verified (:turn/outcome prov)) :verified
      (= :failed (:turn/outcome prov)) :failed
      (and (string? (:assistant/final t)) (seq (str/trim (:assistant/final t)))) :answered
      :else :unknown)))

(defn- r3 [x] (/ (double (Math/round (* 1000.0 (double x)))) 1000.0))

(defn score
  "Score one window of turns. `work-turns` are the turns that spent at least
   one round; the outcome rate over those is the honest denominator."
  [turns]
  (let [turns (vec turns)
        per (mapv turn-rounds turns)
        counts (mapv count per)
        bad (vec (mapcat (fn [rs] (filterv :bad? rs)) per))
        work (filterv (fn [i] (pos? (nth counts i))) (range (count turns)))
        work-outs (mapv (fn [i] (turn-outcome (nth turns i))) work)
        n (count turns)
        total (reduce + 0 counts)
        rpt (if (pos? n) (/ (double total) n) 0.0)
        wor (if (seq work) (/ (double (count (filter #{:verified} work-outs))) (count work)) 0.0)
        orate (if (pos? n) (/ (double (count (filter #(= :verified (turn-outcome %)) turns))) n) 0.0)]
    {:turns n
     :work-turns (count work)
     :rounds total
     :rounds-per-turn (r3 rpt)
     :rounds-max (if (seq counts) (apply max counts) 0)
     :bad-rounds (count bad)
     :bad-rate (r3 (if (pos? total) (/ (double (count bad)) total) 0.0))
     :outcome-rate (r3 orate)
     :work-outcome-rate (r3 wor)
     :waste (into (sorted-map) (frequencies (map (fn [x] (waste-class (:tool x) (:res x))) bad)))
     :fitness (r3 (/ (+ wor 0.01) (+ 1.0 rpt)))}))

(defn window-reports [turns window-n k]
  (let [turns (vec turns)
        total (count turns)]
    (vec (for [i (range k)
               :let [end (- total (* i window-n))
                     start (max 0 (- end window-n))]
               :when (pos? (- end start))]
           {:window (inc i) :from start :to end
            :score (score (subvec turns start end))}))))

(defn session-turns [dir]
  (let [files (->> (file-seq (fs/file dir))
                   (filter (fn [f] (and (fs/regular-file? f) (= "edn" (fs/extension f)))))
                   (sort-by (fn [f] (str (fs/last-modified-time f)))))]
    (vec (mapcat (fn [f]
                   (try (let [d (edn/read-string (slurp (str f)))]
                          (if (and (vector? d) (every? map? d)) d []))
                        (catch Exception _ [])))
                 files))))

(defn report-line [{:keys [window from to score]}]
  (format (str "window %d  turns[%d..%d]  rounds/turn %.2f  max-rounds %d  "
               "bad-rate %.3f  work-outcome %.3f  fitness %.3f  waste %s")
          window from to (:rounds-per-turn score) (:rounds-max score)
          (:bad-rate score) (:work-outcome-rate score) (:fitness score)
          (pr-str (:waste score))))

(defn- turn [rounds final ok?]
  {:tool/requests (mapv (fn [_] {:tool/name "run_workflow"}) rounds)
   :tool/results rounds :assistant/final final :turn/ok ok?})

(defn selftest []
  (let [a (turn [{:status :ok}] "done" true)
        b (turn [{:status :denied :denial/reason "`shell` is locked in `:codemode`"}
                 {:status :ok}] "ok" false)
        c (turn [{:status :ok}
                 {:status :error :error/message "Mismatched delimiter ')' at line 3"}
                 {:status :ok}] "ok" true)
        s (score [a b c])
        reports (window-reports [a b c] 2 2)]
    (assert (= 3 (:turns s)) (str "turns " (:turns s)))
    (assert (= 6 (:rounds s)) (str "rounds " (:rounds s)))
    (assert (= 2.0 (:rounds-per-turn s)) (str "rpt " (:rounds-per-turn s)))
    (assert (= 3 (:rounds-max s)) (str "max " (:rounds-max s)))
    (assert (= 2 (:bad-rounds s)) (str "bad " (:bad-rounds s)))
    (assert (= 3 (:work-turns s)) (str "work " (:work-turns s)))
    (assert (= {:codemode-lock 1 :delimiter 1} (:waste s)) (pr-str (:waste s)))
    (assert (= 0.667 (:work-outcome-rate s)) (str "wor " (:work-outcome-rate s)))
    (assert (= 0.226 (:fitness s)) (str "fitness " (:fitness s)))
    (assert (= 2 (count reports)) (str "windows " (count reports)))
    (assert (= [1 3] ((juxt :from :to) (first reports))) "w1 bounds")
    (assert (= [0 1] ((juxt :from :to) (second reports))) "w2 bounds")
    (assert (str/includes? (report-line (first reports)) "rounds/turn"))
    (println "SELFTEST OK")))

(defn -main [opts]
  (if (:selftest opts)
    (selftest)
    (let [turns (session-turns (or (:sessions opts) default-sessions))
          n (or (:window opts) 300)
          k (or (:windows opts) 1)
          reports (window-reports turns n k)]
      (doseq [r reports] (println (report-line r)))
      (println)
      (println (pr-str (mapv (fn [r] (assoc (:score r) :window (:window r))) reports)))
      (first reports))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main (cli/parse-opts *command-line-args*)))
