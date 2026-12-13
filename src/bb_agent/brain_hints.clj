(ns bb-agent.brain-hints
  "Harness-driven brain-file hints on tool miss (ported from OpenCrabs brain/hints.rs).
   When a tool call fails, searches <home>/brain/knowledge/*.md for relevant
   guidance and injects up to 2 compact snippets (<=900 chars total) directly
   into the error tool result — zero extra round-trip."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.knowledge-usage :as ku]
            [clojure.string :as str]))

(def ^:private max-snippets 2)
(def ^:private snippet-chars 500)
(def ^:private max-hint-chars 900)
(def ^:private min-score 2)

(defonce ^:private corpus-cache (atom {}))

(defn clear-cache!
  "Clear the in-memory brain-hints corpus cache (primarily for tests)."
  []
  (reset! corpus-cache {}))

(def ^:private stopwords
  #{"the" "and" "for" "with" "that" "this" "from" "into" "your" "have"
    "not" "are" "was" "were" "will" "can" "but" "all" "any" "error"
    "failed" "tool" "file" "call" "run" "exit" "code"})

(defn- tokenize [s]
  (->> (str/split (str/lower-case (str (or s ""))) #"[^a-z0-9_./-]+")
       (filter #(and (>= (count %) 3) (not (contains? stopwords %))))
       distinct
       vec))

(defn- best-snippet
  "Extract the highest-scoring paragraph/window from `text` for `q-tokens`."
  [text q-tokens]
  (let [body (str/replace text #"(?s)^---\r?\n.*?\r?\n---\r?\n?" "")
        paras (->> (str/split body #"\r?\n\r?\n+")
                   (map str/trim)
                   (remove str/blank?))
        scored (keep (fn [p]
                       (let [lp (str/lower-case p)
                             hits (count (filter #(str/includes? lp %) q-tokens))]
                         (when (pos? hits)
                           {:hits hits :text p})))
                     paras)]
    (when-let [best (first (sort-by (comp - :hits) scored))]
      (let [t (:text best)]
        (if (> (count t) snippet-chars)
          (str (subs t 0 (dec snippet-chars)) "…")
          t)))))

(defn- knowledge-files []
  (let [dir (fs/path (config/home) "brain" "knowledge")]
    (when (fs/directory? dir)
      (->> (fs/glob dir "*.md")
           (remove #(str/includes? (str (fs/file-name %)) ".bak"))
           (sort-by fs/file-name)))))

(defn- load-corpus
  "Return cached vector of `{:name :text :lt}` for `<home>/brain/knowledge/*.md`,
   re-reading only when the `(path, size, mtime)` signature changes."
  []
  (let [dir (str (fs/path (config/home) "brain" "knowledge"))
        files (knowledge-files)]
    (if (empty? files)
      (do (swap! corpus-cache dissoc dir) [])
      (let [sig (mapv (fn [p]
                        [(str p)
                         (long (fs/size p))
                         (.toMillis (fs/last-modified-time p))])
                      files)
            cached (get @corpus-cache dir)]
        (if (and cached (= sig (:sig cached)))
          (:docs cached)
          (let [docs (vec (keep (fn [path]
                                  (try
                                    (let [text (slurp (str path))]
                                      {:name (str (fs/file-name path))
                                       :text text
                                       :lt (str/lower-case text)})
                                    (catch Exception e
                                      (binding [*out* *err*]
                                        (println "[brain-hints] read failed:" (str path) (.getMessage e)))
                                      nil)))
                                files))]
            (swap! corpus-cache assoc dir {:sig sig :docs docs})
            docs))))))

(defn hints-for
  "Search <home>/brain/knowledge/*.md for guidance relevant to `query` and return
   a compact formatted hint block (<=900 chars), or nil when nothing clears threshold."
  ([query] (hints-for query {}))
  ([query {:keys [max-results record?] :or {max-results max-snippets record? true}}]
   (let [q-tokens (tokenize query)]
     (when (seq q-tokens)
       (let [hit-map (try (or (ku/hits) {}) (catch Exception _ {}))
             scored (keep (fn [{:keys [name text lt]}]
                            (let [score (count (filter #(str/includes? lt %) q-tokens))]
                              (when (>= score min-score)
                                (when-let [snip (best-snippet text q-tokens)]
                                  {:score score
                                   :name name
                                   :snippet snip}))))
                          (load-corpus))
             top (->> scored
                      (sort-by (juxt (comp - :score)
                                     (comp - #(long (get hit-map (:name %) 0)))
                                     :name))
                      (take (max 1 (long max-results))))]
         (when (seq top)
           (when record?
             (doseq [{:keys [name]} top]
               (ku/record! {:page name :action :search-hit :surface :brain-hints})))
           (let [block (str "\n\n─── relevant brain notes ───\n"
                            (str/join "\n"
                                      (map (fn [{:keys [name snippet]}]
                                             (str "• **" name "**: " snippet))
                                           top)))]
             (if (> (count block) max-hint-chars)
               (str (subs block 0 (dec max-hint-chars)) "…")
               block))))))))
