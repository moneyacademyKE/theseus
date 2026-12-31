(ns bb-agent.tool.file-search
  (:require [babashka.fs :as fs]
            [bb-agent.blood-file-search :as blood-search]
            [bb-agent.platform :as platform]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.path :as path]
            [bb-agent.tool.file-search-cache :as cache]
            [clojure.string :as str]))



;; The bounded searchable-text cache, the clipping helpers and the
;; file-eligibility predicates now live in bb-agent.tool.file-search-cache
;; (bd-366c). These aliases keep this namespace's public surface intact.
(def clear-search-text-cache! cache/clear-search-text-cache!)
(def search-text-cache-stats cache/search-text-cache-stats)
(def evict-search-text-cache! cache/evict-search-text-cache!)

(defn- search-file [file mtime size query q-lower compiled-re matcher ctx-lines]
  (if-let [raw (cache/read-searchable-text file mtime size)]
    (let [skip? (and (nil? compiled-re)
                     (if q-lower
                       (not (str/includes? (str/lower-case raw) q-lower))
                       (not (str/includes? raw query))))]
      (if skip?
        []
        (let [lines (vec (str/split-lines raw))
              total (count lines)]
          (->> (range total)
               (keep (fn [idx]
                       (let [line (nth lines idx)]
                         (when (matcher line)
                           (let [hit (cache/grep-line query compiled-re (inc idx) line)]
                             (if (pos? ctx-lines)
                               (assoc hit
                                      :context/before (cache/context-slice lines (max 0 (- idx ctx-lines)) idx)
                                      :context/after (cache/context-slice lines (inc idx) (min total (+ idx 1 ctx-lines))))
                               hit))))))))))
    []))

(defn- compile-glob-matchers [glob-pat]
  (let [pat (when (and (string? glob-pat) (not (str/blank? glob-pat)))
              (str/trim glob-pat))]
    (when pat
      (let [fs-def (java.nio.file.FileSystems/getDefault)
            pats (if (str/includes? pat "/")
                   [pat]
                   [pat (str "**/" pat)])]
        (mapv #(.getPathMatcher fs-def (str "glob:" %)) pats)))))

(defn- visit-file-candidate?
  "Fast attribute-based candidate check during walk-file-tree (ADR 0109):
   reuses BasicFileAttributes for non-symlink regular files and falls back to
   full symlink resolution + protected-secret-path? for symlinks."
  [file ^java.nio.file.attribute.BasicFileAttributes attrs check-secrets? check-size?]
  (cond
    (.isRegularFile attrs)
    (and (or (not check-size?) (<= (.size attrs) common/max-read-bytes))
         (or (not check-secrets?) (not (path/protected-secret-path? file))))

    (.isSymbolicLink attrs)
    (and (fs/regular-file? file)
         (not (path/protected-secret-path? file))
         (or (not check-size?) (not (path/file-too-large? file common/max-read-bytes))))

    :else false))

(defn- glob-files
  "Walk `base` pruning `.git` and `cache/default-ignored-search-dirs` subtrees at
   pre-visit-dir (never descending into .git/objects or node_modules, ADR 0089),
   reusing BasicFileAttributes and deferring file reads + NUL checks to lazy
   scanning (ADR 0109)."
  [base glob-pat]
  (let [base-p (fs/path base)
        matchers (compile-glob-matchers glob-pat)
        check-secrets? (path/subtree-may-contain-secrets? base-p)
        found (java.util.ArrayList.)]
    (fs/walk-file-tree
     base-p
     {:pre-visit-dir
      (fn [dir _attrs]
        (let [dname (str (fs/file-name dir))]
          (if (and (not= dir base-p)
                   (or (= ".git" dname)
                       (contains? cache/default-ignored-search-dirs dname)))
            :skip-subtree
            :continue)))
      :visit-file
      (fn [file ^java.nio.file.attribute.BasicFileAttributes attrs]
        (when (and (visit-file-candidate? file attrs check-secrets? true)
                   (or (nil? matchers)
                       (let [rel (fs/relativize base-p file)]
                         (some #(.matches ^java.nio.file.PathMatcher % rel) matchers))))
          (.add found (if (.isRegularFile attrs)
                        {:file file
                         :mtime (.toMillis (.lastModifiedTime attrs))
                         :size (.size attrs)}
                        {:file file :mtime nil :size nil})))
        :continue)
      :visit-file-failed (fn [_ _] :continue)})
    (vec found)))

(defn- file-matches? [file mtime size query q-lower compiled-re matcher]
  (if-let [raw (cache/read-searchable-text file mtime size)]
    (cond
      (nil? compiled-re)
      (if q-lower
        (str/includes? (str/lower-case raw) q-lower)
        (str/includes? raw query))

      :else
      (boolean (some matcher (str/split-lines raw))))
    false))

(defn- page-arg [value default]
  (if (integer? value) value (or (common/parse-opt-long value) default)))

(defn- search-page [results offset limit result-key]
  (let [page (into [] (comp (drop offset) (take (inc limit))) results)]
    (if (> (count page) limit)
      {result-key (pop page) :truncated? true :next-offset (+ offset limit)}
      {result-key page})))

(def ^:private regex-meta-re
  #"\||\\\w|\.\*|\.\+|\[[^\]]+\]|\([^)]+\)|\^|\$")

(defn- flip-ident-sep [q]
  (cond
    (and (str/includes? q "_") (not (str/includes? q "-"))) (str/replace q "_" "-")
    (and (str/includes? q "-") (not (str/includes? q "_"))) (str/replace q "-" "_")
    :else nil))

(defn- zero-match-hint [query ci? regex matching-paths]
  (when-not regex
    (or (when-not ci?
          (let [ql (str/lower-case query)
                hits (vec (take 3 (matching-paths query ql nil #(str/includes? (str/lower-case %) ql))))]
            (when (seq hits)
              {:case-insensitive-files hits
               :hint (str "0 exact matches, but case-insensitive matches exist in "
                          (str/join ", " hits) " — retry with case_insensitive=true")})))
        (when (re-find regex-meta-re query)
          (let [re (try (if ci?
                          (java.util.regex.Pattern/compile query java.util.regex.Pattern/CASE_INSENSITIVE)
                          (re-pattern query))
                        (catch java.util.regex.PatternSyntaxException _ ::invalid-regex))]
            (when (instance? java.util.regex.Pattern re)
              (let [hits (vec (take 3 (matching-paths query nil re #(boolean (re-find re %)))))]
                (when (seq hits)
                  {:regex-files hits
                   :hint (str "0 literal matches, but regex=true matches in "
                              (str/join ", " hits) " — retry with regex=true")})))))
        (when-let [alt (flip-ident-sep query)]
          (let [al (when ci? (str/lower-case alt))
                m (if al #(str/includes? (str/lower-case %) al) #(str/includes? % alt))
                hits (vec (take 3 (matching-paths alt al nil m)))]
            (when (seq hits)
              {:alternate-identifier-files hits
               :alternate-query alt
               :hint (str "0 exact matches for \"" query "\", but \"" alt "\" matches in "
                          (str/join ", " hits))}))))))

(def ^:private blood-search-min-files
  "Minimum file count before cold-cache literal directory search delegates to
  native `blood-file-search` (below this threshold in-process Babashka is <1ms
  and warms the bounded search-text-cache)."
  40)

(defn- simple-ext-from-glob
  "Extract a plain extension from `*.ext` or `**/*.ext` globs, else nil."
  [glob]
  (when (string? glob)
    (second (re-matches #"(?:\*\*/)?\*\.([A-Za-z0-9]+)" (str/trim glob)))))

(defn- try-blood-search-fastpath
  "Run native `blood-file-search` for cold-cache literal directory searches
  when eligible. Returns a `common/ok-result` map on a hit, or nil to fall
  through to the Babashka path (e.g., on 0 matches so `zero-match-hint` runs)."
  [base query ci? glob limit]
  (let [ext (when glob (simple-ext-from-glob glob))]
    (when (and (or (nil? glob) ext)
               (blood-search/available?))
      (let [res (blood-search/search!
                 (str base) query
                 (cond-> {:limit (inc limit)
                          :ignore-case? ci?
                          :no-fallback? true}
                   ext (assoc :ext ext)))]
        (when (and (:ok? res) (seq (get-in res [:data :matches])))
          (let [raw-matches (get-in res [:data :matches])
                truncated? (or (> (count raw-matches) limit)
                               (boolean (get-in res [:data :truncated])))
                kept (if (> (count raw-matches) limit)
                       (subvec (vec raw-matches) 0 limit)
                       (vec raw-matches))
                formatted (mapv (fn [{:keys [path line text]}]
                                  (assoc (cache/grep-line query nil (long line) (str text))
                                         :path (str path)))
                                kept)
                page (cond-> {:matches formatted}
                       truncated? (assoc :truncated? true :next-offset limit))]
            (common/ok-result
             "search"
             (cond-> (assoc page :path (str base) :query query :engine :blood)
               ci? (assoc :case-insensitive true)
               glob (assoc :glob glob)))))))))

(defn- search-single! [{:keys [path query regex glob context_lines case_insensitive files_only
                               offset max_results engine]}]
  (let [base (path/checked-read-path "search" path)
        query (or query "")
        ci? (boolean case_insensitive)
        fo? (boolean files_only)
        ctx-raw (common/parse-opt-long context_lines)
        offset (page-arg offset 0)
        raw-limit (page-arg max_results common/max-search-results)
        clamped-max-results? (and (integer? raw-limit) (> raw-limit common/max-search-results))
        limit (if clamped-max-results? common/max-search-results raw-limit)
        compiled (when (and regex (not (str/blank? query)))
                   (try {:re (if ci?
                               (java.util.regex.Pattern/compile query java.util.regex.Pattern/CASE_INSENSITIVE)
                               (re-pattern query))}
                        (catch Exception e {:err (str "Invalid regex: " (.getMessage e))})))]
    (cond
      (str/blank? query)
      (common/error-result "search" "search requires non-empty :query" {})

      (= ::common/invalid ctx-raw)
      (common/error-result "search" "context_lines must be a non-negative integer" {:context_lines context_lines})

      (not (and (integer? offset) (<= 0 offset Long/MAX_VALUE)))
      (common/error-result "search" "offset must be a non-negative integer" {})

      (not (and (integer? raw-limit) (pos? raw-limit)))
      (common/error-result "search" (str "max_results must be a positive integer (max " common/max-search-results ")") {})

      (:err compiled)
      (common/error-result "search" (:err compiled) {:query query})

      (= :error (:status base)) base

      (not (fs/exists? base))
      (common/error-result "search" (str "Search path not found: " path) {:path path})

      (and (not (fs/directory? base)) (path/protected-secret-path? base))
      (common/error-result "search"
                           (str "Refused: protected secret path: " path)
                           {:path path :executed? false})

      :else
      (let [ctx-lines (long (max 0 (min cache/max-search-context-lines (or ctx-raw 0))))
            compiled-re (:re compiled)
            q-lower (when (and ci? (nil? compiled-re)) (str/lower-case query))
            matcher (cond
                      compiled-re #(boolean (re-find compiled-re %))
                      q-lower #(str/includes? (str/lower-case %) q-lower)
                      :else #(str/includes? % query))
            files (if (fs/directory? base)
                    (sort-by (comp str :file) (glob-files base glob))
                    (if (cache/searchable-file? nil base)
                      [{:file base :mtime nil :size nil}]
                      []))
            blood-eligible? (and (fs/directory? base)
                                 (nil? compiled-re)
                                 (not fo?)
                                 (zero? offset)
                                 (zero? ctx-lines)
                                 (not (path/subtree-may-contain-secrets? (fs/path base)))
                                 (or (= engine :blood)
                                     (and (zero? (:entries (cache/search-text-cache-stats)))
                                          (>= (count files) blood-search-min-files))))
            blood-hit (when blood-eligible?
                        (try-blood-search-fastpath base query ci? glob limit))]
        (or (when blood-hit
              (cond-> blood-hit
                clamped-max-results? (assoc :clamped-max-results? true)))
            (let [matching-paths (fn [q q-lower compiled-re matcher]
                                   (keep (fn [{:keys [file mtime size]}]
                                           (when (file-matches? file mtime size q q-lower compiled-re matcher)
                                             (str file)))
                                         files))
                  page (if fo?
                         (assoc (search-page (matching-paths query q-lower compiled-re matcher) offset limit :files)
                                :files-only true)
                         (search-page (mapcat (fn [{:keys [file mtime size]}]
                                                (map #(assoc % :path (str file))
                                                     (search-file file mtime size query q-lower compiled-re matcher ctx-lines)))
                                              files)
                                      offset limit :matches))
                  empty-page? (empty? (if fo? (:files page) (:matches page)))
                  zm-hint (when (and (zero? offset) empty-page?)
                            (zero-match-hint query ci? regex matching-paths))]
              (common/ok-result "search" (cond-> (assoc page :path (str base) :query query)
                                           regex (assoc :regex true)
                                           ci? (assoc :case-insensitive true)
                                           (and (not fo?) (pos? ctx-lines)) (assoc :context-lines ctx-lines)
                                           clamped-max-results? (assoc :clamped-max-results? true)
                                           glob (assoc :glob glob)
                                           zm-hint (merge zm-hint)))))))))

(def ^:private max-batch-queries 12)
(def ^:private default-batch-max-results 25)

(defn- keywordize-keys-shallow [m]
  (into {}
        (map (fn [[k v]]
               [(if (keyword? k) k (keyword (str k))) v]))
        m))

(defn- normalize-batch-item [defaults item]
  (cond
    (string? item)
    (assoc defaults :query item)

    (map? item)
    (let [kw-item (keywordize-keys-shallow item)
          q (or (:query kw-item) (:pattern kw-item))]
      (cond-> (merge defaults (dissoc kw-item :pattern :queries :patterns))
        (some? q) (assoc :query q)))

    :else
    ::invalid-item))

(defn- run-batch-item [defaults item]
  (let [sub-args (normalize-batch-item defaults item)]
    (if (= ::invalid-item sub-args)
      {:query (str item)
       :status :error
       :error/message "Batch search item must be a string or map"
       :count 0}
      (try
        (let [res (search-single! sub-args)
              q (or (:query sub-args) "")]
          (if (= :ok (:status res))
            (let [matches (or (:matches res) (:files res) [])]
              (cond-> {:query q
                       :status :ok
                       :matches matches
                       :count (count matches)}
                (:files-only res) (assoc :files-only true :files (:files res))
                (:truncated? res) (assoc :truncated? true)
                (:clamped-max-results? res) (assoc :clamped-max-results? true)
                (:path res) (assoc :path (:path res))
                (:glob res) (assoc :glob (:glob res))))
            {:query q
             :status :error
             :error/message (or (:error/message res) "search failed")
             :count 0}))
        (catch Exception e
          {:query (str (or (:query sub-args) ""))
           :status :error
           :error/message (or (.getMessage e) "search failed")
           :count 0})))))

(defn- search-batch! [args raw-items]
  (if (empty? raw-items)
    (common/error-result "search" "search batch requires a non-empty :queries/:patterns collection" {})
    (let [kw-args (keywordize-keys-shallow args)
          top-max (common/parse-opt-long (:max_results kw-args))
          bounded-max (if (and (integer? top-max) (pos? top-max))
                        (min default-batch-max-results top-max)
                        default-batch-max-results)
          defaults (-> (select-keys kw-args [:path :glob :regex :case_insensitive
                                             :files_only :context_lines :cwd :engine])
                       (assoc :max_results bounded-max))
          taken (vec (take (inc max-batch-queries) raw-items))
          truncated-batch? (> (count taken) max-batch-queries)
          items (if truncated-batch? (subvec taken 0 max-batch-queries) taken)
          futs (mapv #(future (run-batch-item defaults %)) items)
          results (mapv deref futs)
          total-matches (reduce + 0 (map :count results))]
      (common/ok-result
       "search"
       (cond-> {:batch? true
                :count (count results)
                :total-matches total-matches
                :results results}
         truncated-batch? (assoc :batch-truncated? true))))))

(defn search! [args]
  (let [raw-batch (when (map? args)
                    (or (:queries args)
                        (get args "queries")
                        (:patterns args)
                        (get args "patterns")))]
    (if (sequential? raw-batch)
      (search-batch! args raw-batch)
      (search-single! args))))

;; ---------- list_files (depth/glob/ignore-pruned discovery) ----------

(def ^:private default-list-max-depth 3)
(def ^:private max-list-depth 20)
(def ^:private default-list-max-results 100)
(def ^:private max-list-results 500)

(defn list-files! [{:keys [path glob max_depth max_results]}]
  (let [target-path (if (str/blank? (str (or path ""))) "." path)
        base (path/checked-read-path "list_files" target-path)
        depth-raw (common/parse-opt-long max_depth)
        res-raw (common/parse-opt-long max_results)]
    (cond
      (= ::common/invalid depth-raw)
      (common/error-result "list_files" "max_depth must be a positive integer" {:max_depth max_depth})

      (= ::common/invalid res-raw)
      (common/error-result "list_files" "max_results must be a positive integer" {:max_results max_results})

      (= :error (:status base)) base

      (not (fs/directory? base))
      (common/error-result "list_files" (str "Path is not a directory: " target-path) {:path target-path})

      :else
      (let [depth (long (max 1 (min max-list-depth (or depth-raw default-list-max-depth))))
            cap (long (max 1 (min max-list-results (or res-raw default-list-max-results))))
            base-p (fs/path base)
            matchers (compile-glob-matchers glob)
            check-secrets? (path/subtree-may-contain-secrets? base-p)
            found (java.util.ArrayList.)]
        (fs/walk-file-tree
         base-p
         {:max-depth depth
          :pre-visit-dir (fn [dir _attrs]
                           (let [dname (str (fs/file-name dir))]
                             (if (and (not= dir base-p) (or (= ".git" dname) (contains? cache/default-ignored-search-dirs dname)))
                               :skip-subtree :continue)))
          :visit-file (fn [file attrs]
                        (when (visit-file-candidate? file attrs check-secrets? false)
                          (let [rel (fs/relativize base-p file)]
                            (when (or (nil? matchers) (some #(.matches ^java.nio.file.PathMatcher % rel) matchers))
                              (.add found (platform/posix-slashes rel)))))
                        :continue)
          :visit-file-failed (fn [_ _] :continue)})
        (let [all-sorted (vec (sort found))
              total (count all-sorted)
              truncated? (> total cap)
              kept (if truncated? (subvec all-sorted 0 cap) all-sorted)]
          (common/ok-result "list_files"
                            (cond-> {:path (str base-p) :files kept :total-seen total :max-depth depth}
                              truncated? (assoc :truncated? true)
                              glob (assoc :glob glob))))))))
