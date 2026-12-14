(ns bb-agent.time-travel
  "Plandex-style cumulative diff forensics & named time-travel checkpoints (v1.15.0).

   Layers named turn timelines atop `bb-agent.checkpoints` shadow-git snapshots:
   sequential step-N IDs, cumulative unified diff parsing + risk scoring,
   selective single-file restore with path-traversal guard, automatic pre-undo
   safety snapshots (so /undo is itself undoable), and retention GC."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.atomic-io :as aio]
            [bb-agent.checkpoints :as checkpoints]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [bb-agent.session :as session]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

(def ^:private max-diff-chars 8000)

;; Encoding lives in one place. A second copy here drifted from session.clj's
;; (this one collapsed blank ids to "default", session.clj's did not).
(def ^:private safe-sid session/safe-session-id)

(defn- timeline-path [sid]
  (str (fs/path (config/home) "state" "timelines" (str (safe-sid sid) ".edn"))))

(defn- timeline-lock [sid]
  (str (fs/path (config/home) "state" "timelines" (str "." (safe-sid sid) ".lock"))))

(defn- now-iso [] (str (java.time.Instant/now)))

(defn- read-timeline [sid]
  (let [d (aio/read-edn-safe (timeline-path sid) {:steps [] :next-seq 0})]
    (if (and (map? d) (vector? (:steps d)))
      d
      {:steps [] :next-seq 0})))

(defn- mutate-timeline! [sid f]
  (fs/create-dirs (fs/path (config/home) "state" "timelines"))
  (aio/with-file-lock (timeline-lock sid)
    (fn []
      (let [cur (read-timeline sid)
            nxt (f cur)]
        (aio/write-private-file! (timeline-path sid) (pr-str nxt))
        nxt))))

(defn- dir-hash [canon]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (str canon) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) (take 8 bs)))))

(defn- shadow-git-dir [dir]
  (when (and dir (fs/exists? dir))
    (let [canon (str (fs/canonicalize dir))]
      (fs/path (config/home) "state" "checkpoints" (dir-hash canon) ".git"))))

(defn- clean-git-env [git-dir work-tree]
  (let [base (into {} (remove (fn [[k _]] (str/starts-with? (str k) "GIT_"))
                              (System/getenv)))]
    (assoc base
           "GIT_DIR" (str git-dir)
           "GIT_WORK_TREE" (str work-tree))))

(defn- shadow-git! [dir & args]
  (let [canon (str (fs/canonicalize dir))
        gdir (shadow-git-dir canon)]
    (apply p/sh {:env (clean-git-env gdir canon) :dir canon :continue true}
           "git" "-c" "gc.auto=0" "-c" "core.autocrlf=false" args)))

;; ── Timeline Recording & Lookup ──────────────────────────────────────────────

(defn record-checkpoint!
  "Take a named shadow-git checkpoint for `session-id` over workspace `dir`."
  [session-id dir label]
  (let [snap (checkpoints/snapshot! dir label)]
    (if-not (:ok? snap)
      snap
      (let [entry (volatile! nil)]
        (mutate-timeline!
         session-id
         (fn [{:keys [steps next-seq]}]
           (let [n (inc (long (or next-seq 0)))
                 rec {:step-id (str "step-" n)
                      :seq n
                      :commit (:commit snap)
                      :label (str (or label "checkpoint"))
                      :dir (str (fs/canonicalize dir))
                      :created/at (now-iso)}]
             (vreset! entry rec)
             {:next-seq n
              :steps (conj (vec steps) rec)})))
        (assoc @entry :ok? true)))))

(defn list-checkpoints
  "List recorded checkpoints for `session-id`, newest first."
  [session-id]
  (->> (:steps (read-timeline session-id))
       reverse
       vec))

(defn get-checkpoint
  "Find checkpoint by `step-id` (or commit SHA). Defaults to newest if nil."
  [session-id step-id]
  (let [steps (list-checkpoints session-id)]
    (if (str/blank? (str (or step-id "")))
      (first steps)
      (some (fn [s]
              (when (or (= (str step-id) (:step-id s))
                        (= (str step-id) (:commit s)))
                s))
            steps))))

(defn prune-checkpoints!
  "Keep only the newest `keep-n` checkpoints in the session timeline."
  ([session-id] (prune-checkpoints! session-id 30))
  ([session-id keep-n]
   (let [k (max 1 (long keep-n))
         res (mutate-timeline!
              session-id
              (fn [{:keys [steps next-seq]}]
                {:next-seq next-seq
                 :steps (vec (take-last k steps))}))]
     {:kept (count (:steps res))})))

;; ── Cumulative Diff Forensics & Risk Scoring ─────────────────────────────────

(defn parse-diff-stats
  "Parse unified diff into {:files-changed :additions :deletions :files [...] :sensitive-files [...]}."
  [diff-text]
  (let [lines (str/split-lines (str (or diff-text "")))
        files (->> lines
                   (keep #(second (re-find #"^\+\+\+ b/(.+)$" %)))
                   distinct
                   vec)
        adds (count (filter #(and (str/starts-with? % "+") (not (str/starts-with? % "+++"))) lines))
        dels (count (filter #(and (str/starts-with? % "-") (not (str/starts-with? % "---"))) lines))
        sensitive (->> files
                       (filter #(re-find #"(?i)(?:\.env|secret|auth|security|bb\.edn|password|token)" %))
                       vec)]
    {:files-changed (count files)
     :additions adds
     :deletions dels
     :files files
     :sensitive-files sensitive}))

(defn score-diff-risk
  "Score diff risk level (:low | :medium | :high) from parsed diff stats."
  [{:keys [files-changed additions deletions sensitive-files]}]
  (let [churn (+ (long (or additions 0)) (long (or deletions 0)))
        level (cond
                (or (>= (count sensitive-files) 2) (> deletions 120) (> files-changed 12)) :high
                (or (pos? (count sensitive-files)) (> churn 30) (>= files-changed 2)) :medium
                :else :low)]
    {:level level
     :churn churn
     :reasons (cond-> []
                (seq sensitive-files) (conj (str "sensitive: " (str/join ", " sensitive-files)))
                (> files-changed 1) (conj (str files-changed " files modified")))}))

(defn cumulative-diff
  "Return {:ok? :step-id :diff :stats :risk} between checkpoint `step-id` and live `dir`."
  [session-id dir step-id]
  (if-let [cp (get-checkpoint session-id step-id)]
    (let [raw (checkpoints/diff-since dir (:commit cp))
          stats (parse-diff-stats raw)
          risk (score-diff-risk stats)
          {:keys [text truncated? offload-path]}
          (aci/bounded-with-offload!
           raw
           max-diff-chars
           {:session-id session-id
            :tag "time_travel_diff"
            :label "... [diff truncated]"})]
      (cond-> {:ok? true
               :step-id (:step-id cp)
               :commit (:commit cp)
               :diff text
               :stats stats
               :risk risk}
        truncated? (assoc :truncated? true)
        offload-path (assoc :offload/path offload-path)))
    {:ok? false :error "checkpoint-not-found"}))

(defn file-diff
  "Extract the unified diff for one `rel-path` since `step-id`."
  [session-id dir step-id rel-path]
  (if-let [cp (get-checkpoint session-id step-id)]
    (str (:out (shadow-git! dir "diff" (:commit cp) "--" (str rel-path))))
    ""))

;; ── Time-Travel Restore (with auto pre-undo safety snapshot) ─────────────────

(defn- safe-rel-path? [rel]
  (let [s (str (or rel ""))]
    (and (not (str/blank? s))
         (not (platform/absolute-path-str? s))
         (not (str/includes? s ".."))
         (not (str/includes? s "\u0000")))))

(defn restore-file!
  "Selectively restore a single `rel-path` from checkpoint `step-id`."
  [session-id dir step-id rel-path]
  (cond
    (not (safe-rel-path? rel-path))
    {:ok? false :error "invalid-relative-path"}

    :else
    (if-let [cp (get-checkpoint session-id step-id)]
      (let [safety (record-checkpoint! session-id dir (str "pre-restore-" rel-path))
            res (shadow-git! dir "checkout" (:commit cp) "--" (str rel-path))]
        {:ok? (zero? (:exit res))
         :step-id (:step-id cp)
         :file (str rel-path)
         :safety-step-id (:step-id safety)
         :stderr (:err res)})
      {:ok? false :error "checkpoint-not-found"})))

(defn restore-step!
  "Roll back the entire workspace `dir` to `step-id`, recording an automatic
   safety snapshot first so even /undo is reversible."
  [session-id dir step-id]
  (if-let [cp (get-checkpoint session-id step-id)]
    (let [safety (record-checkpoint! session-id dir (str "pre-undo-to-" (:step-id cp)))
          res (checkpoints/restore! dir (:commit cp))]
      (assoc res
             :step-id (:step-id cp)
             :safety-step-id (:step-id safety)))
    {:ok? false :error "checkpoint-not-found"}))

(defn format-checkpoints [session-id]
  (let [cps (list-checkpoints session-id)]
    (if (empty? cps)
      "No checkpoints recorded yet for this session."
      (str "🕰️ Checkpoints (" (count cps) "):\n"
           (str/join "\n"
                     (map #(str "• `" (:step-id %) "` — " (:label %))
                          (take 12 cps)))))))
