(ns bb-agent.what-changed
  "Plain-English \"what changed\" notes, multi-release change intelligence
   (`--since`), and mechanical docs-drift auditing for Theseus (ADRs 0060, 0259).

   The CHANGELOG is the single source of truth: every release writes a
   section there, and this namespace renders either the newest release or a
   bounded `--since vX.Y.Z` range summary, plus audits `docs/INDEX.md` and
   CHANGELOG rendering quality for factual drift."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-what-changed :as blood-wc]
            [bb-agent.config :as config]
            [cheshire.core :as json]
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
    (vec (cond-> out current (conj current)))))

(defn latest [found] (first found))

(defn- strip-markdown
  "Strip markdown links, bold, italics, and backticks while preserving literal
   asterisks inside inline code spans (e.g. `src/**/*.clj`, `0291-*.md`)."
  [s]
  (let [codes (atom [])
        protected (str/replace (str s) #"`([^`]*)`"
                               (fn [[_ inner]]
                                 (let [idx (count @codes)]
                                   (swap! codes conj inner)
                                   (str "\u0000CODE" idx "\u0000"))))
        cleaned (-> protected
                    (str/replace #"\[([^\]]+)\]\([^)]+\)" "$1")
                    (str/replace #"\*\*([^*]*)\*\*" "$1")
                    (str/replace #"\*([^*]*)\*" "$1")
                    (str/replace #"(?<!\S)\*+|\*+(?!\S)" ""))]
    (str/replace cleaned #"\u0000CODE(\d+)\u0000"
                 (fn [[_ i]] (nth @codes (parse-long i) "")))))

(defn- tidy [s]
  (-> s strip-markdown (str/replace #"\s+" " ") str/trim))

(defn- clojure-bang-token?
  "True when a token ending in `!` looks like a Clojure mutating function
   identifier (e.g. `heal!`, `self-heal/heal!`, `verify-changed!`) rather
   than English exclamation punctuation."
  [tok]
  (boolean (and (str/ends-with? tok "!")
                (re-find #"[-/]" tok))))

(defn- first-sentence
  "Extract the first sentence from `lead`, without prematurely chopping on
   Clojure bang functions like `self-heal/heal!` or `verify-changed!`."
  [lead]
  (let [tokens (str/split lead #"\s+")]
    (loop [i 0 acc []]
      (if (>= i (count tokens))
        (str/join " " acc)
        (let [tok (nth tokens i)
              acc* (conj acc tok)
              ends? (and (re-find #"[.!?]$" tok)
                         (not (clojure-bang-token? tok)))]
          (if ends?
            (str/join " " acc*)
            (recur (inc i) acc*)))))))

(defn- plain-lead
  "Drop the maintainer essay that follows an em dash, then keep the first
   sentence."
  [body]
  (let [lead (first (str/split body #"\s+[—–]\s+" 2))]
    (str/trim (first-sentence lead))))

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
                   (str/replace #"(?i)^(?:Engine|Wave|Phase)\s+[A-Z0-9]+\s+[—–-]\s+" "")
                   (str/replace #"(?i) \([^()]*?(?:src/|test/|ADR \d+|GraalVM)[^()]*\)(?=:)" "")
                   plain-lead)]
      (when-not (or (str/blank? body) (noise? body))
        (truncate body max-point-chars)))))

(defn outline-clj
  "Pure-Clojure fallback: collect top-level bullets, including releases without headings."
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

(defn outline
  "Collect top-level bullets, including releases without headings.
   Uses native Blood FFI (`libblood_what_changed.dylib`) when available,
   falling back to `outline-clj`."
  [release]
  (if (blood-wc/ffi-available?)
    (or (blood-wc/outline release)
        (outline-clj release))
    (outline-clj release)))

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

(defn change-intelligence
  "Structured multi-release change-intelligence data for all releases strictly
   newer than `from-version` (newest first)."
  ([found from-version] (change-intelligence found from-version {}))
  ([found from-version {:keys [max-releases] :or {max-releases 10}}]
   (let [target (str/trim (str from-version))
         newer (vec (take-while #(not= (:version %) target) found))
         shown (vec (take max-releases newer))
         rel-rows (mapv (fn [r]
                          (let [pts (vec (mapcat :points (outline r)))]
                            {:version (:version r)
                             :date (:date r)
                             :highlights pts
                             :highlight-count (count pts)}))
                        shown)]
     {:from target
      :to (:version (first newer))
      :release-count (count newer)
      :shown-count (count rel-rows)
      :total-highlights (reduce + 0 (map #(count (mapcat :points (outline %))) newer))
      :releases rel-rows})))

(defn render-since
  "Render a concise multi-release change-intelligence rollup for all releases
   strictly newer than `from-version` (newest first)."
  ([found from-version] (render-since found from-version {}))
  ([found from-version {:keys [max-releases max-total-chars]
                        :or {max-releases 10 max-total-chars 1800}}]
   (let [ci (change-intelligence found from-version {:max-releases max-releases})
         newer-count (:release-count ci)]
     (cond
       (empty? found)
       "No changelog releases found."

       (zero? newer-count)
       (str "✅ Already on " (:from ci) " — no newer releases.")

       :else
       (let [header (str "📈 Theseus change intelligence: " (:from ci) " → " (:to ci)
                         " (" newer-count " release" (when (not= 1 newer-count) "s")
                         ", " (:total-highlights ci) " highlight"
                         (when (not= 1 (:total-highlights ci)) "s") ")")
             rows (mapv (fn [{:keys [version date highlights highlight-count]}]
                          (let [lead (or (first highlights) "maintenance release")
                                more (when (> highlight-count 1)
                                       (str " (+" (dec highlight-count) " more)"))]
                            (str "• " version
                                 (when date (str " (" date ")"))
                                 ": " (truncate lead (if more 105 115))
                                 (or more ""))))
                        (:releases ci))
             extra (when (> newer-count max-releases)
                     (str "… +" (- newer-count max-releases) " earlier release(s)"))]
         (truncate (str/join "\n" (concat [header] rows (when extra [extra])))
                   max-total-chars))))))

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

(defn since
  "Multi-release change summary from `from-version` to latest."
  ([from-version] (since from-version (changelog-path) {}))
  ([from-version path] (since from-version path {}))
  ([from-version path opts]
   (if-let [found (read-releases path)]
     (render-since found from-version opts)
     "No changelog found, so I cannot say what changed.")))

(defn cli-main
  "CLI entrypoint for `bb what-changed [--since vX.Y.Z] [--max N] [--json]`."
  [args]
  (let [a (vec args)
        json? (boolean (some #{"--json"} a))
        since-idx (.indexOf a "--since")
        max-idx (.indexOf a "--max")
        max-n (when (and (>= max-idx 0) (< (inc max-idx) (count a)))
                (try (parse-long (nth a (inc max-idx))) (catch Exception _ nil)))
        opts (cond-> {} max-n (assoc :max-releases (max 1 max-n)))]
    (if (and (>= since-idx 0) (< (inc since-idx) (count a)))
      (let [v (nth a (inc since-idx))]
        (if json?
          (println (json/generate-string
                    (change-intelligence (or (read-releases) []) v opts)))
          (println (since v (changelog-path) opts))))
      (println (current)))))

;; ------------------------------------------------------------ drift audit

(defn- stub-point? [pt]
  (let [s (str/trim (str pt))]
    (or (< (count s) 16)
        (boolean (re-matches #"(?i)^(?:Wave|Phase|Engine)\s+[A-Z0-9]+$" s)))))

(defn- broken-index-links
  "Return relative markdown link targets in `docs/INDEX.md` that do not exist on disk."
  [docs-dir index-txt]
  (->> (re-seq #"\]\(([^)#\s]+)" (str index-txt))
       (map second)
       (remove #(re-find #"^(?:https?://|mailto:|file://|/)" %))
       distinct
       (remove #(fs/exists? (fs/path docs-dir %)))
       vec))

(defn- read-version-clj
  "Extract `(def v \"vX.Y.Z\")` from `src/bb_agent/version.clj`, or nil if absent."
  [repo-root]
  (let [vf (fs/path repo-root "src" "bb_agent" "version.clj")]
    (when (fs/regular-file? vf)
      (second (re-find #"\(def\s+v\s+\"(v\d+\.\d+\.\d+)\"\)" (slurp (str vf)))))))

(defn audit-docs-drift
  "Pure/local mechanical factual-drift audit for a Theseus repo checkout:
   1. Every `docs/adr/NNNN-*.md` file must be linked in `docs/INDEX.md`.
   2. Every relative markdown link in `docs/INDEX.md` must exist on disk.
   3. Latest `CHANGELOG.md` release must render non-stub `what-changed` points.
   4. `src/bb_agent/version.clj` (when present) must match latest `CHANGELOG.md`.
   Returns {:applicable? :ok? :unindexed-adrs :broken-index-links :what-changed-stubs :version-mismatch :latest-version}."
  ([] (audit-docs-drift (System/getProperty "user.dir")))
  ([repo-root]
   (let [docs-dir (fs/path repo-root "docs")
         adr-dir (fs/path docs-dir "adr")
         index-f (fs/path docs-dir "INDEX.md")
         cl-f (fs/path repo-root "CHANGELOG.md")]
     (if-not (and (fs/directory? adr-dir) (fs/regular-file? index-f))
       {:applicable? false :ok? true :unindexed-adrs [] :broken-index-links []
        :what-changed-stubs [] :version-mismatch nil}
       (let [index-txt (slurp (str index-f))
             adrs (->> (fs/list-dir adr-dir)
                       (map fs/file-name)
                       (filter #(re-matches #"\d{4}-.*\.md" %))
                       sort)
             unindexed (vec (remove #(str/includes? index-txt %) adrs))
             broken (broken-index-links docs-dir index-txt)
             latest-rel (when (fs/regular-file? cl-f)
                          (latest (read-releases (str cl-f))))
             pts (when latest-rel (vec (mapcat :points (outline latest-rel))))
             stubs (vec (filter stub-point? pts))
             ver-clj (read-version-clj repo-root)
             ver-mismatch (when (and ver-clj (:version latest-rel)
                                     (not= ver-clj (:version latest-rel)))
                            {:version-clj ver-clj :changelog (:version latest-rel)})]
         {:applicable? true
          :ok? (and (empty? unindexed)
                    (empty? broken)
                    (empty? stubs)
                    (nil? ver-mismatch))
          :latest-version (:version latest-rel)
          :adr-count (count adrs)
          :unindexed-adrs unindexed
          :broken-index-links broken
          :what-changed-stubs stubs
          :version-mismatch ver-mismatch})))))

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
  (or (:chat-id telegram-cfg)
      (:owner-chat-id telegram-cfg)
      (get-in telegram-cfg [:notify :chat-id])
      (first (or (:allowed-chat-ids telegram-cfg)
                 (:allowed-user-ids telegram-cfg)))))

(defn maybe-announce!
  "Tell the owner once per new version. Returns the announced version, or nil
   when there is nothing new or nowhere to send it. A failed send leaves the
   stamp untouched so the next boot retries."
  ([telegram-cfg send!] (maybe-announce! telegram-cfg send! {}))
  ([telegram-cfg send! {:keys [path chat-id] stamp-file :stamp-path}]
   (let [release (latest (read-releases (or path (changelog-path))))
         stamp (or stamp-file (stamp-path))
         seen (last-announced stamp)
         target (or chat-id (notify-chat-id telegram-cfg))]
     (when (and release target (not= (:version release) seen))
       (send! target (render release))
       (mark-announced! (:version release) stamp)
       {:version (:version release)}))))
