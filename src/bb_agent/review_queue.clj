(ns bb-agent.review-queue
  "Multi-lens Code Review Packet builder & Async Review Queue (v1.25.0).

   Evaluates unified diffs across 5 orthogonal deterministic lenses (:anti-slop,
   :security, :complexity, :test-coverage, :correctness), computes weighted risk
   score + verdict, and persists an atomic file-locked async review queue."
  (:require [babashka.fs :as fs]
            [bb-agent.anti-slop :as anti-slop]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.policy :as policy]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn parse-unified-diff
  "Split unified diff text into per-file maps {:file :added-lines :removed-count}."
  [diff-text]
  (let [lines (str/split-lines (str (or diff-text "")))]
    (loop [rem lines cur-file nil added [] removed 0 out []]
      (if (empty? rem)
        (cond-> out
          cur-file (conj {:file cur-file :added-lines added :removed-count removed}))
        (let [line (first rem)]
          (cond
            (str/starts-with? line "+++ ")
            (let [raw (str/trim (subs line 4))
                  clean (cond-> raw (str/starts-with? raw "b/") (subs 2))
                  prev-out (cond-> out
                             cur-file (conj {:file cur-file :added-lines added :removed-count removed}))]
              (recur (rest rem) (when-not (= clean "/dev/null") clean) [] 0 prev-out))

            (and cur-file (str/starts-with? line "+") (not (str/starts-with? line "+++")))
            (recur (rest rem) cur-file (conj added (subs line 1)) removed out)

            (and cur-file (str/starts-with? line "-") (not (str/starts-with? line "---")))
            (recur (rest rem) cur-file added (inc removed) out)

            :else
            (recur (rest rem) cur-file added removed out)))))))

(defn- lint-slop-lens [files]
  (let [hits (vec (for [{:keys [file added-lines]} files
                        :let [txt (str/join "\n" added-lines)]
                        :when (not (str/blank? txt))
                        f (anti-slop/detect-file-slop file txt)]
                    f))]
    {:count (count hits)
     :findings hits
     :risk (min 40 (* 20 (count hits)))}))

(defn- security-lens [files]
  (let [sec-hits (vec (for [{:keys [file added-lines]} files
                            :let [txt (str/join "\n" added-lines)
                                  scan (policy/scan-secrets txt)]
                            f (:findings scan)]
                        (assoc f :file file)))
        risk (min 60 (* 50 (count sec-hits)))]
    {:count (count sec-hits)
     :findings sec-hits
     :risk risk}))

(defn- complexity-lens [files]
  (let [total-added (reduce + 0 (map #(count (:added-lines %)) files))
        heavy (vec (for [{:keys [file added-lines]} files
                         :when (> (count added-lines) 400)]
                     {:file file :added-lines (count added-lines)}))]
    {:count (count heavy)
     :total-added total-added
     :findings heavy
     :risk (if (seq heavy) 20 0)}))

(defn- test-coverage-lens [files]
  (let [names (map :file files)
        src-code (filter #(and (str/starts-with? % "src/")
                               (not (str/ends-with? % "version.clj")))
                         names)
        test-edits (filter #(str/starts-with? % "test/") names)
        findings (if (and (seq src-code) (empty? test-edits))
                   [{:message "Modified src/ without accompanying test/ changes"
                     :files (vec src-code)}]
                   [])]
    {:count (count findings)
     :findings findings
     :risk (if (seq findings) 15 0)}))

(defn- correctness-lens [files]
  (let [bak-hits (for [{:keys [file]} files
                       :when (str/includes? file ".bak")]
                   {:file file :message "Backup .bak file included in diff"})
        marker-hits (for [{:keys [file added-lines]} files
                          line added-lines
                          :when (re-find #"(?:<<<<<<<\s|>>>>>>>\s)" line)]
                      {:file file :message "Merge conflict marker in added lines"})
        all (vec (concat bak-hits marker-hits))]
    {:count (count all)
     :findings all
     :risk (min 40 (* 35 (count all)))}))

(defn build-review-packet
  "Run all 5 deterministic lenses on unified diff and return scored review packet."
  [{:keys [id title author diff] :or {title "Untitled Change" author "autonomous"}}]
  (let [files (parse-unified-diff diff)
        lenses {:anti-slop (lint-slop-lens files)
                :security (security-lens files)
                :complexity (complexity-lens files)
                :test-coverage (test-coverage-lens files)
                :correctness (correctness-lens files)}
        raw-risk (reduce + 0 (map (comp :risk val) lenses))
        risk (min 100 (long raw-risk))
        verdict (cond
                  (>= risk 55) :request-changes
                  (>= risk 20) :review-carefully
                  :else :approve)]
    {:id (or id (str "rev-" (subs (str (random-uuid)) 0 8)))
     :title title
     :author author
     :created-at (str (java.time.Instant/now))
     :status :pending
     :files (mapv :file files)
     :risk-score risk
     :verdict verdict
     :lenses lenses
     :comments []}))

(defn- queue-path []
  (str (fs/path (config/home) "state" "review-queue.edn")))

(defn- read-queue-raw []
  (let [p (queue-path)]
    (if (fs/regular-file? p)
      (try (vec (or (edn/read-string (slurp p)) []))
           (catch Exception e
             (binding [*out* *err*]
               (println (str "[review-queue] malformed queue: " (.getMessage e))))
             []))
      [])))

(defn- mutate-queue! [f]
  (fs/create-dirs (fs/path (config/home) "state"))
  (aio/with-file-lock (str (queue-path) ".lock")
    (fn []
      (let [cur (read-queue-raw)
            res (f cur)]
        (aio/write-private-file! (queue-path) (pr-str (:queue res)))
        (:result res)))))

(defn enqueue!
  "Analyze `item` (or prebuilt packet) across 5 lenses and persist to review queue."
  [item]
  (let [pkt (if (:lenses item) item (build-review-packet item))]
    (mutate-queue!
     (fn [q]
       {:queue (vec (take-last 200 (conj q pkt)))
        :result pkt}))))

(defn list-queue
  ([] (list-queue nil))
  ([status-filter]
   (let [q (read-queue-raw)]
     (if status-filter
       (filterv #(= (keyword status-filter) (:status %)) q)
       q))))

(defn get-packet [id]
  (first (filter #(= (str id) (:id %)) (read-queue-raw))))

(defn- update-packet! [id f]
  (mutate-queue!
   (fn [q]
     (let [found (volatile! nil)
           nxt (mapv (fn [p]
                       (if (= (str id) (:id p))
                         (let [u (f p)] (vreset! found u) u)
                         p))
                     q)]
       {:queue nxt :result @found}))))

(defn comment! [id reviewer note]
  (update-packet! id
                  (fn [p]
                    (update p :comments (fnil conj [])
                            {:reviewer (str reviewer)
                             :note (str note)
                             :ts (str (java.time.Instant/now))}))))

(defn approve! [id reviewer]
  (update-packet! id
                  (fn [p]
                    (assoc p :status :approved :reviewed-by (str reviewer)
                           :reviewed-at (str (java.time.Instant/now))))))

(defn reject! [id reviewer reason]
  (update-packet! id
                  (fn [p]
                    (-> p
                        (assoc :status :changes-requested :reviewed-by (str reviewer)
                               :rejection-reason (str reason)
                               :reviewed-at (str (java.time.Instant/now)))
                        (update :comments (fnil conj [])
                                {:reviewer (str reviewer)
                                 :note (str "Changes requested: " reason)
                                 :ts (str (java.time.Instant/now))})))))

(defn queue-stats []
  (let [q (read-queue-raw)
        by (frequencies (map :status q))]
    {:total (count q)
     :pending (long (get by :pending 0))
     :approved (long (get by :approved 0))
     :changes-requested (long (get by :changes-requested 0))}))

(defn format-queue-report []
  (let [st (queue-stats)
        pend (take 5 (list-queue :pending))]
    (str "🔎 **Async Review Queue** — pending=`" (:pending st)
         "`, approved=`" (:approved st)
         "`, changes=`" (:changes-requested st) "`\n"
         (if (empty? pend)
           "Queue clear."
           (str/join "\n"
                     (map (fn [{:keys [id title risk-score verdict]}]
                            (str "• `" id "` **" title "** [risk=" risk-score "/100 · " (name verdict) "]"))
                          pend))))))

(defn -main [& _]
  (println (format-queue-report)))
