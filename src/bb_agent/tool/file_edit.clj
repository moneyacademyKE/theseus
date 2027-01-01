(ns bb-agent.tool.file-edit
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-brace-delims :as blood-brace-delims]
            [bb-agent.blood-edit-match :as blood-edit-match]
            [bb-agent.config :as config]
            [bb-agent.hashline :as hashline]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.path-lock :as path-lock]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.file-io :as fio]
            [bb-agent.tool.file-search :as search]
            [bb-agent.tool.path :as path]
            [clojure.string :as str]))

(def default-verify-cmd-timeout-ms 60000)

(def ^:private brace-check-exts
  #{"blood" "rs" "go" "js" "ts" "tsx" "jsx" "java" "c" "h" "cpp" "hpp" "css" "json"})

(defn- delimiter-check-path? [p]
  (when (string? p)
    (let [ext (some-> (fs/extension p) str/lower-case)]
      (contains? brace-check-exts ext))))

(defn delimiter-balance-clj
  "Pure-Clojure comment/string-aware delimiter counter for brace languages.
   Returns {:ok? bool :unclosed char-or-nil :unexpected char-or-nil :line line-no}."
  [content]
  (let [s (str content)
        n (count s)
        match-open {\) \( \] \[ \} \{}]
    (loop [i 0 line 1 state :code stack []]
      (if (>= i n)
        (if (empty? stack)
          {:ok? true}
          (let [[ch ln] (peek stack)]
            {:ok? false :unclosed ch :line ln}))
        (let [ch (.charAt s i)
              nxt (when (< (inc i) n) (.charAt s (inc i)))]
          (case state
            :line-comment
            (recur (inc i) (if (= ch \newline) (inc line) line)
                   (if (= ch \newline) :code :line-comment) stack)

            :block-comment
            (if (and (= ch \*) (= nxt \/))
              (recur (+ i 2) line :code stack)
              (recur (inc i) (if (= ch \newline) (inc line) line) :block-comment stack))

            :dquote
            (cond
              (and (= ch \\) nxt) (recur (+ i 2) (if (= nxt \newline) (inc line) line) :dquote stack)
              (= ch \") (recur (inc i) line :code stack)
              :else (recur (inc i) (if (= ch \newline) (inc line) line) :dquote stack))

            :squote
            (cond
              (and (= ch \\) nxt) (recur (+ i 2) (if (= nxt \newline) (inc line) line) :squote stack)
              (= ch \') (recur (inc i) line :code stack)
              :else (recur (inc i) (if (= ch \newline) (inc line) line) :squote stack))

            :code
            (cond
              (and (= ch \/) (= nxt \/)) (recur (+ i 2) line :line-comment stack)
              (and (= ch \/) (= nxt \*)) (recur (+ i 2) line :block-comment stack)
              (= ch \") (recur (inc i) line :dquote stack)
              (= ch \') (recur (inc i) line :squote stack)
              (contains? #{\( \[ \{} ch) (recur (inc i) line :code (conj stack [ch line]))
              (contains? #{\) \] \}} ch)
              (if (and (seq stack) (= (first (peek stack)) (get match-open ch)))
                (recur (inc i) line :code (pop stack))
                {:ok? false :unexpected ch :line line})
              :else (recur (inc i) (if (= ch \newline) (inc line) line) :code stack))))))))

(defn delimiter-balance
  "Pure, comment/string-aware delimiter counter for brace languages.
   Uses native Blood FFI when available, falling back to `delimiter-balance-clj`.
   Returns {:ok? bool :unclosed char-or-nil :unexpected char-or-nil :line line-no}."
  [content]
  (or (when (blood-brace-delims/ffi-available?)
        (blood-brace-delims/delimiter-balance content))
      (delimiter-balance-clj content)))

(defn delimiter-transition-warning
  "Return a non-blocking warning string ONLY when an edit transitions a supported
   brace-language file from balanced to unbalanced delimiters."
  [path before after]
  (when (delimiter-check-path? path)
    (let [b (delimiter-balance before)
          a (delimiter-balance after)]
      (when (and (:ok? b) (not (:ok? a)))
        (if (:unexpected a)
          (str "Unbalanced delimiters introduced in " path ": unexpected '"
               (:unexpected a) "' near line " (:line a))
          (str "Unbalanced delimiters introduced in " path ": unclosed '"
               (:unclosed a) "' opened at line " (:line a)))))))

;; ---------- surgical edit_file ----------

(defn- count-occurrences [haystack needle]
  (if (empty? needle)
    0
    (loop [idx 0 cnt 0]
      (let [found (.indexOf ^String haystack ^String needle (int idx))]
        (if (neg? found)
          cnt
          (recur (+ found (count needle)) (inc cnt)))))))

(defn- exact-match-lines
  "Return up to 10 1-based starting line numbers for exact occurrences of needle."
  [haystack needle]
  (if (empty? needle)
    []
    (loop [idx 0 acc []]
      (if (>= (count acc) 10)
        acc
        (let [found (.indexOf ^String haystack ^String needle (int idx))]
          (if (neg? found)
            acc
            (let [line-no (inc (count (re-seq #"\n" (subs haystack 0 found))))]
              (recur (+ found (count needle)) (conj acc line-no)))))))))

(defn- match-contexts
  "Pure: render up to 5 bounded 3-line numbered context windows around 1-based
   ambiguous `match-lines` so the agent disambiguates in one turn without extra
   `read_file` calls (ADR 0212)."
  [file-lines match-lines]
  (let [total (count file-lines)]
    (when (and (pos? total) (seq match-lines))
      (->> (take 5 match-lines)
           (map (fn [line-no]
                  (let [lo (max 0 (- (long line-no) 2))
                        hi (min total (+ (long line-no) 1))]
                    (->> (range lo hi)
                         (map (fn [i]
                                (let [ln (nth file-lines i)
                                      clipped (if (> (count ln) 120)
                                                (str (subs ln 0 120) "…")
                                                ln)]
                                  (str (inc i) ": " clipped))))
                         (str/join "\n")))))
           (str/join "\n---\n")))))

(defn- line-tokens [s]
  (set (re-seq #"[A-Za-z0-9_/?!$*+=<>.~:-]{2,}" (str/lower-case (str s)))))

(defn- format-nearest-line-hint
  "Format the 1-based `line-no` hint map `{:line :text :context}` from `file-lines`."
  [file-lines line-no]
  (when (and (some? line-no) (<= 1 (long line-no) (count file-lines)))
    (let [line-no (long line-no)
          snippet (str/trim (nth file-lines (dec line-no)))
          lo (max 0 (- line-no 3))
          hi (min (count file-lines) (+ line-no 2))
          ctx-str (->> (range lo hi)
                       (map (fn [i]
                              (let [ln (nth file-lines i)
                                    clipped (if (> (count ln) 120)
                                              (str (subs ln 0 120) "…")
                                              ln)]
                                (str (inc i) ": " clipped))))
                       (str/join "\n"))]
      {:line line-no
       :text (if (> (count snippet) 100)
               (str (subs snippet 0 100) "...")
               snippet)
       :context ctx-str})))

(defn- nearest-line-hint
  "Find the 1-based line in file-lines with highest token overlap (>= 0.4)
   against the first non-blank line of needle-lines, or nil if no close line."
  [file-lines needle-lines]
  (when-let [anchor (first (remove str/blank? needle-lines))]
    (let [a-toks (line-tokens anchor)]
      (when (seq a-toks)
        (let [best (reduce-kv
                    (fn [acc idx line]
                      (let [l-toks (line-tokens line)
                            shared (count (filter l-toks a-toks))
                            score (/ (double shared) (double (count a-toks)))]
                        (if (> score (:score acc))
                          {:score score :line (inc idx)}
                          acc)))
                    {:score 0.0 :line nil}
                    file-lines)]
          (when (>= (:score best) 0.4)
            (format-nearest-line-hint file-lines (:line best))))))))

(defn- leading-ws [s]
  (or (re-find #"^[ \t]*" (str s)) ""))

(defn- reindent-replacement
  "Adjust `rep-lines` by the leading-whitespace delta between the matched
   file block (`matched-lines`) and `needle-lines` so fuzzy-line edits never
   corrupt file indentation."
  [matched-lines needle-lines rep-lines]
  (let [m-anchor (first (remove str/blank? matched-lines))
        n-anchor (first (remove str/blank? needle-lines))]
    (if (or (nil? m-anchor) (nil? n-anchor))
      rep-lines
      (let [m-ws (leading-ws m-anchor)
            n-ws (leading-ws n-anchor)]
        (cond
          (= m-ws n-ws) rep-lines

          (and (> (count m-ws) (count n-ws))
               (str/starts-with? m-ws n-ws))
          (let [add-prefix (subs m-ws (count n-ws))]
            (mapv (fn [ln] (if (str/blank? ln) ln (str add-prefix ln))) rep-lines))

          (and (> (count n-ws) (count m-ws))
               (str/starts-with? n-ws m-ws))
          (let [drop-prefix (subs n-ws (count m-ws))]
            (mapv (fn [ln]
                    (cond
                      (str/blank? ln) ln
                      (str/starts-with? ln drop-prefix) (subs ln (count drop-prefix))
                      :else ln))
                  rep-lines))

          :else rep-lines)))))

(defn- fuzzy-line-matches
  "Find 0-based start line indices where trimmed lines match needle-lines."
  [file-lines needle-lines]
  (let [n (count needle-lines)
        f-len (count file-lines)
        norm-needle (mapv str/trim needle-lines)]
    (if (or (zero? n) (> n f-len))
      []
      (filterv (fn [i]
                 (= norm-needle
                    (mapv #(str/trim (nth file-lines (+ i %))) (range n))))
               (range (inc (- f-len n)))))))

(defn- apply-edit-transform
  "Pure transform returning {:ok true :content ... :mode ... :replacements ...}
   or {:error \"...\"}."
  [original {:keys [old_text new_text replace_all start_line end_line start_anchor end_anchor]}]
  (let [new-s (str (or new_text ""))
        s-line (common/parse-opt-long start_line)
        e-line (common/parse-opt-long end_line)]
    (cond
      (some? start_anchor)
      (hashline/apply-hashline-edit original {:start_anchor start_anchor
                                              :end_anchor end_anchor
                                              :new_text new-s})

      (or (= :bb-agent.tool.common/invalid s-line) (= :bb-agent.tool.common/invalid e-line))
      {:error "start_line and end_line must be positive integers"}

      (and s-line e-line)
      (let [trailing-nl? (str/ends-with? original "\n")
            lines (vec (str/split-lines original))
            total (count lines)]
        (cond
          (or (< s-line 1) (< e-line s-line) (> e-line total))
          {:error (str "Invalid line range " s-line ".." e-line " for file with " total " lines")}

          :else
          (let [before (subvec lines 0 (dec s-line))
                after (subvec lines e-line)
                replacement-lines (if (empty? new-s) [] (str/split-lines new-s))
                joined (str/join "\n" (concat before replacement-lines after))
                final-s (if (and trailing-nl? (not (str/ends-with? joined "\n")))
                          (str joined "\n")
                          joined)]
            {:ok true :content final-s :mode :line-range :replacements 1})))

      (and (string? old_text) (not (empty? old_text)))
      (let [cnt (count-occurrences original old_text)]
        (cond
          (and (> cnt 1) (not replace_all))
          (let [mlines (exact-match-lines original old_text)
                ctxs (match-contexts (vec (str/split-lines original)) mlines)]
            (cond-> {:error (str "Ambiguous match: old_text matched " cnt
                                 " times (on lines " (str/join ", " mlines)
                                 "). Provide more surrounding context, use start_line/end_line, or set replace_all=true."
                                 (when ctxs (str "\n" ctxs)))
                     :match-lines mlines}
              ctxs (assoc :match-contexts ctxs)))

          (pos? cnt)
          (let [updated (if replace_all
                          (str/replace original old_text new-s)
                          (str/replace-first original old_text new-s))]
            {:ok true :content updated :mode :exact :replacements (if replace_all cnt 1)})

          :else
          ;; Whitespace-trimmed line-block fallback (unique match only).
          (let [trailing-nl? (str/ends-with? original "\n")
                file-lines (vec (str/split-lines original))
                needle-lines (vec (str/split-lines old_text))
                native-res (when (blood-edit-match/ffi-available?)
                             (blood-edit-match/fuzzy-match original old_text))
                hits (if (some? native-res)
                       (:hits native-res)
                       (fuzzy-line-matches file-lines needle-lines))]
            (cond
              (zero? (count hits))
              (if-let [hint (if (some? native-res)
                              (format-nearest-line-hint file-lines (:nearest-line native-res))
                              (nearest-line-hint file-lines needle-lines))]
                (let [nl (:line hint)
                      lo (max 1 (- (long nl) 10))
                      hi (min (count file-lines) (+ (long nl) 10))]
                  {:error (str "old_text not found in file (exact or trimmed-line match). "
                               "Closest match near line " nl ":\n" (:context hint)
                               "\nTip: do NOT resend the same old_text — re-read lines "
                               lo "-" hi " or use start_line/end_line.")
                   :nearest-line nl
                   :nearest-context (:context hint)})
                {:error "old_text not found in file (exact or trimmed-line match)"})

              (> (count hits) 1)
              (let [mlines (vec (take 10 (map inc hits)))
                    ctxs (match-contexts file-lines mlines)]
                (cond-> {:error (str "Ambiguous fuzzy match: old_text matched " (count hits)
                                     " line blocks (on lines " (str/join ", " mlines)
                                     "). Provide more surrounding context or use start_line/end_line."
                                     (when ctxs (str "\n" ctxs)))
                         :match-lines mlines}
                  ctxs (assoc :match-contexts ctxs)))

              :else
              (let [start-idx (first hits)
                    end-idx (+ start-idx (count needle-lines))
                    before (subvec file-lines 0 start-idx)
                    matched-block (subvec file-lines start-idx end-idx)
                    after (subvec file-lines end-idx)
                    raw-rep (if (empty? new-s) [] (vec (str/split-lines new-s)))
                    rep-lines (reindent-replacement matched-block needle-lines raw-rep)
                    joined (str/join "\n" (concat before rep-lines after))
                    final-s (if (and trailing-nl? (not (str/ends-with? joined "\n")))
                              (str joined "\n")
                              joined)]
                {:ok true :content final-s :mode :fuzzy-lines :replacements 1})))))

      :else
      {:error "edit_file requires either (old_text + new_text), (start_line + end_line + new_text), (start_anchor + new_text), or a non-empty edits vector"})))

(defn- normalize-edit-arg-lf [norm-lf arg]
  (cond-> arg
    (string? (:old_text arg)) (update :old_text norm-lf)
    (string? (:new_text arg)) (update :new_text norm-lf)))

(defn- apply-edits-transform
  "Atomically apply a non-empty sequential vector of edit maps in memory.
   Returns {:ok true :content ... :mode :multi-edit :replacements n :edits-applied m}
   or {:error ... :edit-index i ...} on the first failing edit without touching disk."
  [original edits norm-lf?]
  (let [norm-lf (fn [s] (if (string? s) (str/replace s "\r\n" "\n") s))]
    (cond
      (not (and (sequential? edits) (seq edits)))
      {:error "edit_file :edits must be a non-empty vector of edit maps"}

      (not (every? map? edits))
      {:error "Every item in edit_file :edits must be a map"}

      :else
      (let [res (reduce
                 (fn [{:keys [content replacements]} [idx item]]
                   (let [norm-item (if norm-lf? (normalize-edit-arg-lf norm-lf item) item)
                         tx (apply-edit-transform content norm-item)]
                     (if (:error tx)
                       (reduced (assoc tx
                                       :edit-index idx
                                       :error (str "Edit #" (inc idx) " failed: " (:error tx))))
                       {:content (:content tx)
                        :replacements (+ replacements (long (or (:replacements tx) 1)))})))
                 {:content original :replacements 0}
                 (map-indexed vector edits))]
        (if (:error res)
          res
          {:ok true
           :content (:content res)
           :mode :multi-edit
           :replacements (:replacements res)
           :edits-applied (count edits)})))))

(defn- preview-diff [original updated]
  (let [lines #(if (empty? %) [] (str/split % #"(?<=\n)"))
        before (lines original)
        after (lines updated)
        common-lines (fn [a b] (count (take-while true? (map = a b))))
        prefix (common-lines before after)
        suffix (common-lines (rseq (subvec before prefix))
                             (rseq (subvec after prefix)))
        excerpt (fn [v]
                  (let [span (subvec v prefix (- (count v) suffix))
                        text (apply str span)
                        limit 2000]
                    {:lines (count span)
                     :text (subs text 0 (min limit (count text)))
                     :truncated? (> (count text) limit)}))]
    {:start-line (inc prefix) :before (excerpt before) :after (excerpt after)}))

(defn- preview-write-verdict [path]
  ;; Match guard-write!'s lexical home lookup without calling its snapshot seam.
  (let [home (fs/path (config/home))
        target (fs/normalize (fs/absolutize (fs/path path)))]
    (when (fs/starts-with? target home)
      (let [tier (knowledge/tier-of (str (fs/relativize home target)))]
        (when (= :forbidden tier)
          {:tier tier :verdict :refused})))))

(declare edit-file!)

(defn- write-batch-entry! [{:keys [path content preview session/id]}]
  ;; This door wrote whatever it was handed: no delimiter check and no load check,
  ;; so a whole-file :content write or an :files batch entry could land a namespace
  ;; that cannot compile even though the anchor-edit path refused it (bd-978f).
  (let [target (path/checked-write-path "edit_file" path)
        syn (fio/syntax-check-content path content)]
    (cond
      (= :error (:status target)) target
      (path/protected-write-path? target)
      (common/error-result "edit_file" (str "Refused: protected secret path: " path) {:path path :executed? false})
      (not (:ok? syn))
      (common/error-result "edit_file" (fio/syntax-refusal-message path syn)
                           {:path path :executed? false :refusal/reason (:reason syn)})
      preview
      (common/ok-result "edit_file" {:path (str target) :mode :create-preview :chars (count content)})
      :else
      (do
        (fs/create-dirs (fs/parent target))
        (path-lock/with-path-lock (str target) (fn [_] (aio/write-atomic-file! target content)))
        (search/evict-search-text-cache! target)
        (when id (fio/mark-fully-read! id target content))
        (common/ok-result "edit_file" {:path (str target) :mode :write :chars (count content)})))))

(defn- syntax-refusal-message [path syn]
  ;; Delegates the load-fault wording to the single owner so every door says the
  ;; same thing about the same class (bd-978f).
  (if (= :unloadable (:reason syn))
    (fio/syntax-refusal-message path syn)
    (let [base (str "Refused: invalid " (:kind syn) " syntax after edit in " path ": " (:error syn))]
      (if (contains? (set ["Clojure" "EDN"]) (:kind syn))
        (str base "\nTip: use clj_edit (replace_form / update_form) for structural Clojure/EDN edits to avoid delimiter imbalance.")
        base))))

(defn- run-timed-verify! [vcmd vcwd]
  (when (and (string? vcmd) (not (str/blank? vcmd)))
    (let [t0 (System/nanoTime)
          res ((requiring-resolve 'bb-agent.tool.process/run-verify-cmd!)
               vcmd vcwd default-verify-cmd-timeout-ms)
          ms (max 0 (long (/ (- (System/nanoTime) t0) 1000000)))]
      (when res
        {:verify res :verify/ms ms}))))

(defn- extract-path
  "Return the first non-blank string path across common path key aliases."
  [m]
  (when (map? m)
    (some (fn [k]
            (let [v (get m k)]
              (when (and (string? v) (not (str/blank? v)))
                v)))
          [:path :file :file_path :filepath :target
           "path" "file" "file_path" "filepath" "target"])))

(defn- edit-files-batch! [{:keys [files preview verify_cmd cwd] :as args}]
  (let [items (vec (take 12 files))
        parent-path (extract-path args)]
    (if (empty? items)
      (common/error-result "edit_file" "edit_file :files must be a non-empty array of file edit objects" {})
      ;; One bad item must not discard the items behind it. Every item is
      ;; attempted, each row carries its own status, and the batch is an error
      ;; only because at least one row is. The caller reads :files per row
      ;; instead of re-requesting edits the tool was already told to make.
      (loop [rem items acc []]
        (if (empty? rem)
          (let [failed-indexes (vec (keep-indexed (fn [i row] (when (not= :ok (:status row)) i)) acc))
                base {:batch? true :count (count acc) :files acc}]
            (if (empty? failed-indexes)
              (let [vcmd (or verify_cmd (get args "verify_cmd"))
                    vcwd (or cwd (System/getProperty "user.dir"))
                    verify-info (when-not preview (run-timed-verify! vcmd vcwd))]
                (common/ok-result "edit_file" (cond-> base verify-info (merge verify-info))))
              (let [row (nth acc (first failed-indexes))
                    applied (- (count acc) (count failed-indexes))
                    ctor (if (pos? applied) common/partial-result common/error-result)]
                (ctor
                 "edit_file"
                 (str "Batch edit failed on item #" (first failed-indexes)
                      " (" (:path row) "): " (:error/message row)
                      " — " (count failed-indexes) " of " (count acc)
                      " item(s) failed, " applied " applied — read :files per row.")
                 (assoc base
                        :failed-index (first failed-indexes)
                        :failed-indexes failed-indexes
                        :applied-count applied)))))
          (let [item (first rem)
                item-path (when (map? item) (or (extract-path item) parent-path))
                item* (when (map? item)
                        (cond-> item
                          item-path (assoc :path item-path)
                          (and (nil? (:content item)) (string? (:text item)))
                          (assoc :content (:text item))))
                row (cond
                      (not (map? item))
                      {:status :error
                       :error/message "Every item in edit_file :files must be an object with :path"}

                      (nil? item-path)
                      {:status :error
                       :error/message (str "missing :path (keys: "
                                           (pr-str (vec (sort-by str (keys item))))
                                           ") — pass {:files [{:path \"src/foo.clj\" :old_text \"...\" :new_text \"...\"}]}")}

                      :else
                      (let [res (if (string? (:content item*))
                                  (write-batch-entry! (assoc item* :preview preview :session/id (:session/id args)))
                                  (edit-file! (-> item*
                                                  (dissoc :verify_cmd "verify_cmd" :files :file)
                                                  (assoc :cwd cwd
                                                         :session/id (:session/id args)
                                                         :preview preview))))]
                        (if (= :error (:status res))
                          {:path (or (:path res) (:path item*))
                           :status :error
                           :error/message (:error/message res)}
                          (select-keys res [:path :status :mode :replacements :edits-applied :chars]))))]
            (recur (rest rem) (conj acc row))))))))

(defn edit-file! [{:keys [path preview] :as args}]
  (let [path (or (extract-path args) path)]
    (cond
      (sequential? (:files args))
      (edit-files-batch! args)

      (and (or (string? (:content args)) (string? (:text args)))
           (nil? (:old_text args))
           (nil? (:edits args)))
      (let [content (or (:content args) (:text args))
            res (write-batch-entry! (assoc args :path path :content content :preview preview))
          vcmd (or (:verify_cmd args) (get args "verify_cmd"))
          vcwd (or (:cwd args) (System/getProperty "user.dir"))]
      (if (and (= :ok (:status res)) (not preview))
        (if-let [verify-info (run-timed-verify! vcmd vcwd)]
          (merge res verify-info)
          res)
        res))

    :else
    (let [sid (:session/id args)
        target (path/checked-write-path "edit_file" path)]
    (cond
      (= :error (:status target)) target

      (path/protected-write-path? target)
      (common/error-result "edit_file"
                           (str "Refused: protected secret path: " path)
                           {:path path :executed? false})

      (not (fs/exists? target))
      (path/not-found-error "edit_file" path)

      (fs/directory? target)
      (common/error-result "edit_file" (str "Path is a directory: " path) {:path path})

      (path/file-too-large? target common/max-read-bytes)
      (common/error-result "edit_file" (str "File too large: " path)
                           {:path path :max/bytes common/max-read-bytes})

      (path/binary-file? target)
      (common/error-result "edit_file"
                           (str "Refused: binary file cannot be text-edited: " path)
                           {:path path :executed? false :binary? true})

      (and sid (fio/externally-modified? sid target))
      (common/error-result "edit_file"
                           (str "Refused: file was modified externally since your last read_file (" path
                                "). Re-read the file first before editing.")
                           {:path path :executed? false :stale-read? true})

      :else
      (let [original (slurp (str target))
            bom? (str/starts-with? original "\uFEFF")
            crlf-n (count (re-seq #"\r\n" original))
            lf-n (count (re-seq #"\n" original))
            crlf? (and (pos? crlf-n) (>= (* 2 crlf-n) lf-n))
            norm-lf (fn [s] (if (string? s) (str/replace s "\r\n" "\n") s))
            stripped (cond-> original
                       bom? (subs 1)
                       (pos? crlf-n) norm-lf)
            norm-args (if (or (pos? crlf-n) bom?)
                        (normalize-edit-arg-lf norm-lf args)
                        args)
            tx (if (contains? args :edits)
                 (apply-edits-transform stripped (:edits args) (or (pos? crlf-n) bom?))
                 (apply-edit-transform stripped norm-args))]
        (cond
          (:error tx)
          (common/error-result "edit_file" (:error tx)
                               (cond-> {:path path}
                                 (some? (:edit-index tx)) (assoc :edit-index (:edit-index tx))
                                 (:match-lines tx) (assoc :match-lines (:match-lines tx))
                                 (:match-contexts tx) (assoc :match-contexts (:match-contexts tx))
                                 (:nearest-line tx) (assoc :nearest-line (:nearest-line tx))
                                 (:nearest-context tx) (assoc :nearest-context (:nearest-context tx))))

          (= stripped (:content tx))
          (common/error-result "edit_file"
                               "No-op edit: new_text is identical to existing content — no changes made."
                               {:path path :no-op? true :executed? false})

          :else
          (let [updated (cond-> (:content tx)
                          crlf? (str/replace "\n" "\r\n")
                          bom? (->> (str "\uFEFF")))
                bytes (count (.getBytes ^String updated "UTF-8"))
                syn (fio/syntax-check-content path updated)]
            (cond
              (> bytes common/max-write-bytes)
              (common/error-result "edit_file"
                                   (str "Result too large for edit_file: " path)
                                   {:path path :max/bytes common/max-write-bytes :bytes bytes})

              (not (:ok? syn))
              (common/error-result "edit_file"
                                   (syntax-refusal-message path syn)
                                   {:path path :executed? false})

              :else
              (let [guard (if (true? preview)
                            (preview-write-verdict path)
                            (knowledge/guard-write! path))
                    delim-warn (delimiter-transition-warning path original updated)
                    result (cond-> {:path (str target)
                                    :bytes bytes
                                    :mode (:mode tx)
                                    :replacements (:replacements tx)
                                    :changed? (not= original updated)}
                             (:edits-applied tx) (assoc :edits-applied (:edits-applied tx))
                             delim-warn (assoc :warnings [delim-warn]))]
                (cond
                  (= :refused (:verdict guard))
                  (common/error-result "edit_file"
                                       (str "edit refused by protection tier ("
                                            (name (:tier guard)) "): " path)
                                       {:path path :tier (:tier guard)})

                  (true? preview)
                  (common/ok-result "edit_file" (assoc result :preview? true
                                                             :diff (preview-diff original updated)))

                  :else
                  (do
                    (path-lock/with-path-lock
                      (str target)
                      (fn [_] (aio/write-atomic-file! target updated)))
                    (search/evict-search-text-cache! target)
                    (when-let [sid (:session/id args)]
                      (when (fio/was-fully-read? sid target)
                        (fio/mark-fully-read! sid target updated)))
                    (let [vcmd (or (:verify_cmd args) (get args "verify_cmd"))
                          vcwd (or (:cwd args) (str (fs/parent target)) (System/getProperty "user.dir"))
                          verify-info (run-timed-verify! vcmd vcwd)]
                      (merge (common/ok-result "edit_file"
                                               (merge (cond-> result
                                                        verify-info (merge verify-info))
                                                      (when (repl/clojure-file? target)
                                                        (repl-ops/try-reload-file-ns!
                                                         target
                                                         (or (:cwd args) (System/getProperty "user.dir"))
                                                         (:session/id args)))))
                             (when-let [snap (:snapshot guard)]
                               {:snapshot snap})))))))))))))))
