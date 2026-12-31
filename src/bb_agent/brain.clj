(ns bb-agent.brain
  (:require [babashka.fs :as fs]
            [bb-agent.blood-brain-search :as blood-brain-search]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(def ledger-files
  "Append-only history ledgers in <home>/brain/ that grow without bound and must
  never be concatenated whole into every turn's system prompt."
  #{"improvements.md" "wins.md"})

(defn brain-dir []
  (fs/path (config/home) "brain"))

(defn load-brain
  "Concatenate identity .md files in <home>/brain, sorted by filename,
  each under a `## filename` header. Excludes append-only ledgers
  (`improvements.md`, `wins.md`), which enter `load-brain-context` as an
  on-demand index. Empty string when missing or empty."
  ([]
   (load-brain (str (brain-dir))))
  ([dir]
   (if-not (fs/exists? dir)
     ""
     (let [files (->> (fs/glob dir "*.md")
                      (remove #(contains? ledger-files (fs/file-name %)))
                      (sort-by fs/file-name))]
       (if (seq files)
         (str/join "\n\n"
                   (map (fn [f]
                          (str "## " (fs/file-name f) "\n" (slurp (str f))))
                        files))
         "")))))

(defn ledger-index
  "One summary line per present append-only ledger (`improvements.md`,
  `wins.md`): `name — append-only ledger (N chars, M lines)`. Keeps full
  ledger history out of per-turn injection while keeping it discoverable."
  ([]
   (ledger-index (str (brain-dir))))
  ([dir]
   (if-not (fs/exists? dir)
     []
     (->> (fs/glob dir "*.md")
          (filter #(contains? ledger-files (fs/file-name %)))
          (sort-by fs/file-name)
          (mapv (fn [f]
                  (let [text (slurp (str f))
                        lines (if (empty? text) 0 (count (str/split-lines text)))]
                    (format "%s — append-only ledger (%d chars, %d lines)"
                            (fs/file-name f) (count text) lines))))))))

(defn- scope-line
  "One-line scope marker for a knowledge file: its `Owns:` line, else
  the first non-empty line. Nil when the file has neither."
  [path]
  (let [lines (str/split-lines (slurp (str path)))]
    (or (some #(when (re-find #"Owns:" %) (str/trim %)) lines)
        (some #(when (seq (str/trim %)) (str/trim %)) lines))))

(defn quarantined-page?
  "True when a knowledge page has been marked `status: quarantined` or carries
   a `revoked-by:` header (ADR 0143 source-revocation)."
  [path]
  (try
    (let [head (let [txt (slurp (str path))]
                 (subs txt 0 (min 600 (count txt))))]
      (boolean (re-find #"(?mi)^(?:status:\s*quarantined|revoked-by:)" head)))
    (catch Exception _ false)))

(defn knowledge-index
  "One line per brain/knowledge/*.md: `name — scope`. The index rides in
  the system message; full content loads on demand (cat the file) when
  its scope matches the current task. Excludes quarantined/revoked pages.
  Empty when the dir is missing or holds no markdown — top-level brain
  files stay always-loaded identity."
  ([]
   (knowledge-index (str (brain-dir))))
  ([dir]
   (let [kd (fs/path dir "knowledge")]
     (if-not (fs/exists? (str kd))
       []
       (->> (sort-by fs/file-name (fs/glob (str kd) "*.md"))
            (remove quarantined-page?)
            (keep (fn [f]
                    (when-let [scope (scope-line f)]
                      (str (fs/file-name f) " — " scope)))))))))

(defn- sort-recall-candidates [candidates]
  (->> candidates
       (sort-by (juxt (comp #(if (= :strong %) 0 1) :quality)
                      (comp - :score)
                      :name))
       vec))

(defn- recall-candidates-clj [kd tokens]
  (->> (fs/glob (str kd) "*.md")
       (sort-by fs/file-name)
       (remove quarantined-page?)
       (map (fn [f]
              (let [name (fs/file-name f)
                    text (slurp (str f))
                    hay (str/lower-case (str name " " text))
                    score (if (empty? tokens)
                            1
                            (count (filter #(str/includes? hay %) tokens)))]
                {:name name
                 :path (str f)
                 :text text
                 :score score
                 :quality (if (or (<= (count tokens) 1)
                                  (> score 1))
                            :strong
                            :review-only)})))
       (filter #(pos? (:score %)))
       sort-recall-candidates))

(defn- recall-candidates-blood [kd tokens cap-pages]
  (when (and (seq tokens) (blood-brain-search/available?))
    (try
      (let [res (blood-brain-search/search!
                 (str kd)
                 (str/join " " (sort tokens))
                 {:limit (max 32 (* 4 cap-pages))
                  :no-fallback? true})]
        (when (:ok? res)
          (let [kd-real (fs/canonicalize kd)]
            (->> (get-in res [:data :hits])
                 (keep (fn [hit]
                         (let [p (:path hit)]
                           (when (and (string? p)
                                      (str/ends-with? p ".md")
                                      (fs/regular-file? p)
                                      (= kd-real (fs/canonicalize (fs/parent p)))
                                      (not (quarantined-page? p)))
                             (let [name (fs/file-name p)
                                   text (slurp p)
                                   matched (long (or (:matched_terms hit)
                                                     (count (filter #(str/includes?
                                                                      (str/lower-case (str name " " text)) %)
                                                                    tokens))))
                                   score (long (or (:score hit) matched))]
                               (when (and (pos? score) (pos? matched))
                                 {:name name
                                  :path p
                                  :text text
                                  :score score
                                  :quality (if (or (<= (count tokens) 1)
                                                   (> matched 1))
                                             :strong
                                             :review-only)}))))))
                 sort-recall-candidates))))
      (catch Exception _ nil))))

(defn recall-lessons
  "Lesson recall budget: return strong matches in `:pages` and one-token
   matches from multi-token queries in a separate, bounded `:review-only` list.
   Delegates corpus scan and ranking to native `blood-brain-search` when
   available, preserving quarantine filtering and falling back cleanly to
   pure Clojure when the binary is absent or errors."
  ([query] (recall-lessons (str (brain-dir)) query {}))
  ([dir query] (recall-lessons dir query {}))
  ([dir query {:keys [max-pages max-chars] :or {max-pages 2 max-chars 4000}}]
   (let [kd (fs/path dir "knowledge")
         cap-pages (max 1 (long max-pages))
         cap-chars (max 64 (long max-chars))
         tokens (set (re-seq #"[a-z0-9_-]{3,}" (str/lower-case (str (or query "")))))
         candidates (if-not (fs/exists? (str kd))
                      []
                      (or (recall-candidates-blood kd tokens cap-pages)
                          (recall-candidates-clj kd tokens)))]
     (loop [remaining candidates
            pages []
            review-only []
            used 0
            capped? false]
       (cond
         (empty? remaining)
         {:pages pages
          :review-only review-only
          :total-chars used
          :capped? capped?}

         (>= (+ (count pages) (count review-only)) cap-pages)
         {:pages pages
          :review-only review-only
          :total-chars used
          :capped? true}

         (>= used cap-chars)
         {:pages pages
          :review-only review-only
          :total-chars used
          :capped? true}

         :else
         (let [{:keys [name path text score quality]} (first remaining)
               available (- cap-chars used)
               truncated? (> (count text) available)
               snippet (if truncated? (subs text 0 available) text)
               page (cond-> {:name name
                             :path path
                             :score score
                             :content snippet
                             :truncated? truncated?}
                      (= quality :review-only)
                      (assoc :match-quality :review-only))]
           (recur (rest remaining)
                  (if (= quality :strong) (conj pages page) pages)
                  (if (= quality :review-only) (conj review-only page) review-only)
                  (+ used (count snippet))
                  (or capped? truncated?))))))))

(def ^:private brain-context-cache
  "Bounded per-directory fingerprint cache for `load-brain-context` (ADR 0116).
   Keyed by directory string and validated against sorted [name mtime size]
   tuples for both `dir/*.md` and `dir/knowledge/*.md`."
  (atom {}))

(def ^:private max-brain-cache-dirs 32)

(defn- md-dir-fingerprint [^java.io.File d]
  (if-not (.isDirectory d)
    nil
    (let [fs (.listFiles d)]
      (if-not fs
        []
        (->> fs
             (keep (fn [^java.io.File f]
                     (when (.isFile f)
                       (let [n (.getName f)]
                         (when (str/ends-with? n ".md")
                           [n (.lastModified f) (.length f)])))))
             (sort-by first)
             vec)))))

(defn- brain-dir-fingerprint [dir]
  (let [root (java.io.File. (str dir))]
    (if-not (.exists root)
      ::missing
      [(md-dir-fingerprint root)
       (md-dir-fingerprint (java.io.File. root "knowledge"))])))

(defn load-brain-context
  "Identity (brain/*.md excluding append-only ledgers) always in-context;
  append-only ledgers (improvements.md, wins.md) and knowledge pages
  (brain/knowledge/*.md) enter as compact indexes with on-demand read
  instructions so per-turn cost stays bounded as history grows."
  ([]
   (load-brain-context (str (brain-dir))))
  ([dir]
   (let [dir-s (str dir)
         sig (brain-dir-fingerprint dir-s)
         cached (get @brain-context-cache dir-s)]
     (if (and cached (= sig (:sig cached)))
       (:context cached)
       (let [body (load-brain dir-s)
             ledgers (ledger-index dir-s)
             idx (knowledge-index dir-s)
             sections (cond-> []
                        (seq body) (conj body)
                        (seq ledgers)
                        (conj (str "## Ledgers (index only — read/tail brain/<name> when history is needed)\n"
                                   (str/join "\n" ledgers)))
                        (seq idx)
                        (conj (str "## Knowledge files (index only — cat brain/knowledge/<name> when its scope matches the task)\n"
                                   (str/join "\n" idx))))
             ctx (str/join "\n\n" sections)]
         (swap! brain-context-cache
                (fn [m]
                  (let [m* (if (>= (count m) max-brain-cache-dirs) {} m)]
                    (assoc m* dir-s {:sig sig :context ctx}))))
         ctx)))))

(defn- sized-rows
  [paths]
  (let [raw (->> paths
                 (map (fn [f] {:name (fs/file-name f)
                               :chars (count (slurp (str f)))}))
                 (sort-by :chars >)
                 vec)
        total (reduce + 0 (map :chars raw))
        rows (mapv (fn [r]
                     (assoc r :share (if (pos? total)
                                       (* 100.0 (/ (:chars r) total))
                                       0.0)))
                   raw)]
    [rows total]))

(defn context-cost
  "What the always-on brain injection costs, separating always-injected
   identity files from indexed append-only ledgers (`improvements.md`,
   `wins.md`) and knowledge pages.

   A missing directory returns {:status :missing :files []} and NO counts."
  ([]
   (context-cost (str (brain-dir))))
  ([dir]
   (if-not (fs/exists? dir)
     {:status :missing :files []}
     (let [all-md (sort-by fs/file-name (fs/glob dir "*.md"))
           id-files (remove #(contains? ledger-files (fs/file-name %)) all-md)
           ledger-paths (filter #(contains? ledger-files (fs/file-name %)) all-md)
           [rows total] (sized-rows id-files)
           [ledger-rows ledger-total] (sized-rows ledger-paths)
           ledgers (ledger-index dir)
           ledgers-chars (count (str/join "\n" ledgers))
           idx (knowledge-index dir)
           idx-chars (count (str/join "\n" idx))
           injected (count (load-brain-context dir))]
       {:status :ok
        :files rows
        :identity-chars total
        :ledgers ledger-rows
        :ledger-lines (count ledgers)
        :ledger-chars ledger-total
        :ledger-index-chars ledgers-chars
        :index-lines (count idx)
        :index-chars idx-chars
        :injected-chars injected
        :approx-tokens (quot injected 4)
        :basis "approx-tokens = injected-chars / 4 (chars-per-token rule of thumb, not a provider tokenizer)"
        :negative-scope (str "counts the brain injection this process would build, not what the provider "
                             "accepted: history, memories, semantic context, skills and tool payloads ride "
                             "alongside it and are not measured here. chars are Clojure chars, not bytes "
                             "or tokens; no file was trimmed or rewritten.")}))))

(defn context-cost-report
  "The printout for `context-cost`: identity files by share, indexed
   append-only ledgers kept on disk, knowledge index, and the estimate's
   basis beside the estimate. Exits are the caller's business."
  ([dir]
   (let [c (context-cost dir)]
     (if (= :missing (:status c))
       (str "context cost: MISSING — no brain dir at " dir
            "\nnot-checked: nothing was measured, so this is not a zero-cost corpus.")
       (let [dom (first (:files c))]
         (str/join
          "\n"
          (concat
           [(str "context cost: " (:injected-chars c) " chars always injected per turn"
                 " (~" (:approx-tokens c) " tokens) — " (:basis c))]
           (map (fn [r]
                  (format "  %7d chars  %5.1f%%  %s" (:chars r) (:share r) (:name r)))
                (:files c))
           [(if dom
              (str "dominant: " (:name dom) " is " (format "%.1f" (:share dom))
                   "% of the always-on brain identity (" (:identity-chars c)
                   " chars of identity brain/*.md)")
              "dominant: none (0 chars of identity brain/*.md)")]
           (when (seq (:ledgers c))
             (concat
              [(str "ledgers index (on disk, not injected): " (:ledger-lines c) " file(s), "
                    (:ledger-chars c) " chars on disk (" (:ledger-index-chars c)
                    " chars in index summary)")]
              (map (fn [r]
                     (format "  %7d chars  (indexed) %s" (:chars r) (:name r)))
                   (:ledgers c))))
           [(str "knowledge index: " (:index-lines c) " line(s), " (:index-chars c)
                 " chars — one `name — scope` line per page, which IS flat as the corpus grows")
            (str "negative scope: " (:negative-scope c))]))))))
  ([]
   (context-cost-report (str (brain-dir)))))

(defn context-cost-print!
  ([dir] (print (context-cost-report dir)) (flush))
  ([] (context-cost-print! (str (brain-dir)))))

(defn -main
  "CLI for `bb context-cost [brain-dir]`. A missing path exits 2 and names it:
   not-found is not an empty corpus, the shape `bb coords externals` already uses."
  [args]
  (let [dir (or (first args) (str (brain-dir)))]
    (context-cost-print! dir)
    (println)
    (if (fs/exists? dir) 0 2)))
