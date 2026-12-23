(ns bb-agent.what-changed
  "Plain-English \"what changed\" notes for Theseus updates.

   The CHANGELOG is the only source of truth: every release already writes a
   section there, and this namespace only reads it. It turns the newest
   released section into a short message a person can read in fifteen seconds.

   Two triggers, one renderer:
     - `bb changes` and `/changes` in chat  -> on demand
     - `maybe-announce!` at boot            -> once per new version

   Announcing is idempotent by stamp. The last version told to the owner is
   persisted, so a restart or a hot reload does not repeat itself. The stamp
   is written only after a send succeeds, so a failed send can retry."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private release-heading
  #"^##\s+(v\d+\.\d+\.\d+)(?:\s*-\s*(\d{4}-\d{2}-\d{2}))?\s*$")

(def ^:private section-heading #"^###\s+(.+?)\s*$")

;; Receipts a maintainer wants and an owner does not.
(def ^:private noise-prefixes
  ["Verified receipts" "Chaos & Tests" "Verification" "Tests" "Receipts"])

(def max-points 6)
(def max-point-chars 150)
(def max-total-chars 900)

;; ---------------------------------------------------------------- parse

(defn releases
  "Parse CHANGELOG text into newest-first releases:
   {:version \"v1.43.0\" :date \"2026-12-04\" :lines [...]}
   `## Unreleased` is skipped — it is not an update anyone can observe yet."
  [text]
  (let [{:keys [current out]}
        (reduce
         (fn [{:keys [current out] :as acc} line]
           (if-let [[_ version date] (re-matches release-heading line)]
             {:current {:version version :date date :lines []}
              :out (cond-> out current (conj current))}
             (if current
               (assoc acc :current (update current :lines conj line))
               acc)))
         {:current nil :out []}
         (str/split-lines (or text "")))]
    ;; Headings are reduced top-to-bottom, so the first one closed is the newest.
    (vec (cond-> out current (conj current)))))

(defn latest [found] (first found))

(defn- strip-markdown [s]
  (-> s
      (str/replace #"\[([^\]]+)\]\([^)]+\)" "$1")
      (str/replace #"`([^`]*)`" "$1")
      (str/replace #"\*\*([^*]*)\*\*" "$1")
      (str/replace #"\*([^*]*)\*" "$1")))

(defn- tidy [s]
  (-> s strip-markdown (str/replace #"\s+" " ") str/trim))

(defn- plain-lead
  "Drop the maintainer essay that follows an em dash, then keep the first
   sentence."
  [body]
  (let [lead (first (str/split body #"\s+[—–]\s+" 2))]
    (str/trim
     (if-let [sentence (second (re-find #"^(.+?[.!?])(?:\s|$)" lead))]
       sentence
       lead))))

(defn- truncate [s n]
  (if (<= (count s) n)
    s
    (let [cut (subs s 0 (dec n))
          at (str/last-index-of cut " ")]
      (str (subs cut 0 (if (and at (> at (* n 0.6))) at (dec n))) "…"))))

(defn- noise? [point]
  (some #(str/starts-with? point %) noise-prefixes))

(defn- point-of [line]
  (when (re-find #"^[-*]\s+\S" line)
    (let [body (-> line
                   (str/replace #"^[-*]\s+" "")
                   tidy
                   (str/replace #"(?i)^Engine \d+\s+[—–-]\s+" "")
                   (str/replace #"(?i) \([^()]*?(?:src/|test/|ADR \d+|GraalVM)[^()]*\)(?=:)" "")
                   plain-lead)]
      (when-not (or (str/blank? body) (noise? body))
        (truncate body max-point-chars)))))

(defn outline
  "Collect top-level bullets, including releases without headings."
  [release]
  (->> (reduce
        (fn [areas line]
          (if-let [[_ heading] (re-matches section-heading line)]
            (let [title (tidy heading)
                  area (first (str/split title #"\s+[—-]\s+"))]
              (conj areas {:area (cond
                                   (re-find #"(?i)^(?:tests?|verification|chaos|receipts?|verified receipts|live benchmark)(?:$|\s*&|:)" area) nil
                                   (re-find #"(?i)\bADR \d+" title) "Highlights"
                                   :else area)
                           :points []}))
            (if-let [point (and (:area (peek areas)) (point-of line))]
              (update-in areas [(dec (count areas)) :points] conj point)
              areas)))
        [{:area "Highlights" :points []}] (:lines release))
       (filterv #(seq (:points %)))))

;; --------------------------------------------------------------- render

(defn render
  "One short message for one release. Six lines of change beat sixty unread."
  ([release] (render release {}))
  ([release {:keys [max-points max-total-chars]
             :or {max-points max-points max-total-chars max-total-chars}}]
   (let [areas (->> (outline release) (filter #(seq (:points %))))
         lines (reduce
                (fn [{:keys [lines used] :as acc} {:keys [area points]}]
                  (if (>= used max-points)
                    acc
                    (let [room (- max-points used)
                          picked (take room points)
                          block (into [(str area ":")] (map #(str "  • " %) picked))]
                      {:lines (into lines block)
                       :used (+ used (count picked))})))
                {:lines [] :used 0}
                areas)
         header (str "🆕 Theseus " (:version release)
                     (when (:date release) (str " (" (:date release) ")"))
                     " — what changed")
         body (if (seq (:lines lines))
                (str header "\n" (str/join "\n" (:lines lines)))
                (str header "\n  • no user-visible changes listed — maintenance release"))]
     (truncate body max-total-chars))))

;; --------------------------------------------------------------- source

(defn changelog-path
  "Find CHANGELOG.md from the running process upward. The daemon's cwd is the
   repo root, but tests and one-off CLIs are not always so lucky."
  ([] (changelog-path (System/getProperty "user.dir")))
  ([start]
   (loop [dir (fs/absolutize start) hops 0]
     (let [candidate (fs/path dir "CHANGELOG.md")]
       (cond
         (fs/exists? candidate) (str candidate)
         (or (nil? (fs/parent dir)) (>= hops 4)) nil
         :else (recur (fs/parent dir) (inc hops)))))))

(defn read-releases
  ([] (read-releases (changelog-path)))
  ([path]
   (when (and path (fs/exists? path))
     (releases (slurp path)))))

(defn current
  "The newest released note, or a plain sentence when no changelog exists."
  ([] (current (changelog-path)))
  ([path]
   (if-let [release (latest (read-releases path))]
     (render release)
     "No changelog found, so I cannot say what changed.")))

;; --------------------------------------------------------------- stamp

(defn stamp-path [] (str (config/home) "/state/what-changed.edn"))

(defn last-announced
  ([] (last-announced (stamp-path)))
  ([path]
   (when (fs/exists? path)
     (:version (try (edn/read-string (slurp path))
                    (catch Exception _
                      {:version nil :corrupt? true}))))))

(defn mark-announced!
  ([version] (mark-announced! version (stamp-path)))
  ([version path]
   (fs/create-dirs (fs/parent path))
   (aio/write-private-file! path (pr-str {:version version
                                          :at (str (java.time.Instant/now))}))
   version))

;; --------------------------------------------------------------- announce

(defn- notify-chat-id [telegram-cfg]
  ;; Production config carries only :allowed-chat-ids (owner DMs), so an
  ;; explicit :chat-id wins but the allow-list is the real-world fallback.
  (or (:chat-id telegram-cfg)
      (:owner-chat-id telegram-cfg)
      (get-in telegram-cfg [:notify :chat-id])
      (first (or (:allowed-chat-ids telegram-cfg)
                 (:allowed-user-ids telegram-cfg)))))

(defn maybe-announce!
  "Tell the owner once per new version. Returns the announced version, or nil
   when there is nothing new or nowhere to send it. A failed send leaves the
   stamp untouched so the next boot retries. Callers wrap this in try/catch:
   an announcement failure must never take the poller down."
  ([telegram-cfg send!] (maybe-announce! telegram-cfg send! {}))
  ([telegram-cfg send! {:keys [path chat-id] stamp-file :stamp-path}]
   (let [release (latest (read-releases (or path (changelog-path))))
         ;; NB: binding the opts key as `stamp-path` used to shadow the fn of the
         ;; same name, so the 2-arity boot announce NPE'd and no note ever
         ;; shipped. Keep the fn name free; bind the option as `stamp-file`.
         stamp (or stamp-file (stamp-path))
         seen (last-announced stamp)
         target (or chat-id (notify-chat-id telegram-cfg))]
     (when (and release target (not= (:version release) seen))
       (send! target (render release))
       (mark-announced! (:version release) stamp)
       {:version (:version release)}))))
