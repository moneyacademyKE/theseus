(ns bb-agent.clj-edit
  "Zero-dependency structural top-level Clojure form editor powered by
   Babashka's built-in `edamame.core` exact `{:row :col :end-row :end-col}`
   source spans (ADR 0122).

   Supports `list_forms`, `replace_form`, `insert_after`, `insert_before`, and
   `delete_form` by top-level symbol name while preserving every comment,
   blank line, and surrounding form byte-for-byte. Validates both the incoming
   form and the full resulting file via `edamame`, writes atomically under
   `path-lock`, and automatically reloads the namespace if a live nREPL server
   is active for `cwd`."
  (:require [bb-agent.ast-tx :as ast-tx]
            [bb-agent.atomic-io :as aio]
            [bb-agent.clj-delims :as clj-delims]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.path-lock :as path-lock]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.file :as tool-file]
            [bb-agent.tool.path :as path]
            [clojure.string :as str]
            [edamame.core :as edamame]))

(defn- line-starts
  "Return a vector of 0-based char indices where each 1-based line begins."
  [^String s]
  (let [n (.length s)]
    (loop [i 0 acc [0]]
      (if (< i n)
        (let [ch (.charAt s i)]
          (if (= ch \newline)
            (recur (inc i) (conj acc (inc i)))
            (recur (inc i) acc)))
        acc))))

(defn- row-col->offset [starts total-len row col]
  (let [idx (dec (long row))
        base (if (< idx (count starts)) (nth starts idx) total-len)]
    (min total-len (+ base (dec (long col))))))

(defn- form-summary [form starts total-len]
  (let [m (meta form)]
    (when (and (:row m) (:col m) (:end-row m) (:end-col m))
      (let [kind (if (and (seq? form) (symbol? (first form)))
                   (name (first form))
                   "expr")
            sym-name (or (when (and (seq? form) (>= (count form) 2) (symbol? (second form)))
                           (str (second form)))
                         (when (= "comment" kind) "comment"))
            start (row-col->offset starts total-len (:row m) (:col m))
            end (row-col->offset starts total-len (:end-row m) (:end-col m))]
        {:kind kind
         :name sym-name
         :row (:row m)
         :end-row (:end-row m)
         :start start
         :end end}))))

(defn index-forms
  "Parse all top-level Clojure forms in `source` and return `{:ok? true :forms [...]}`
   or `{:ok? false :error msg}`."
  [source]
  (let [s (str (or source ""))]
    (try
      (let [forms (edamame/parse-string-all s {:all true
                                               :auto-resolve {:current 'user}
                                               :readers (fn [_] identity)})
            starts (line-starts s)
            total (.length ^String s)]
        {:ok? true
         :forms (vec (keep #(form-summary % starts total) forms))})
      (catch Exception e
        {:ok? false :error (:error (clj-delims/enrich-parse-error s e))}))))

(defn- validate-clojure-snippet [snippet]
  (let [s (str (or snippet ""))]
    (if (str/blank? s)
      {:ok? false :error "Replacement/inserted :form must be non-blank Clojure code"}
      (try
        (let [forms (edamame/parse-string-all s {:all true
                                                 :auto-resolve {:current 'user}
                                                 :readers (fn [_] identity)})]
          (if (seq forms)
            {:ok? true :count (count forms)}
            {:ok? false :error ":form contains no Clojure expressions"}))
        (catch Exception e
          {:ok? false :error (str "Invalid Clojure syntax in :form: "
                                  (:error (clj-delims/enrich-parse-error s e)))})))))

(defn- resolve-target-form [forms sym-name occurrence]
  (let [target (some-> sym-name str str/trim)
        matches (filterv #(= target (:name %)) forms)]
    (cond
      (str/blank? (or target ""))
      {:error "Structural edit requires :symbol (top-level form name)"}

      (empty? matches)
      {:error (str "No top-level form named `" target "` found. Available: "
                   (str/join ", " (keep :name forms)))}

      (= 1 (count matches))
      {:form (first matches)}

      (and (integer? occurrence) (<= 1 occurrence (count matches)))
      {:form (nth matches (dec occurrence))}

      :else
      {:error (str "Multiple top-level forms named `" target "` at lines "
                   (str/join ", " (map :row matches))
                   " — pass 1-based :occurrence to disambiguate")})))

(defn apply-structural-edit
  "Pure structural transformation over `source`.
   `op`: `:list-forms` | `:read-form` | `:replace-form` | `:insert-after` | `:insert-before` | `:delete-form`."
  [source {:keys [op symbol form occurrence]}]
  (let [s (str (or source ""))
        op-kw (keyword (str/replace (str/lower-case (name (or op :list-forms))) "_" "-"))
        idx (index-forms s)]
    (if-not (:ok? idx)
      {:ok? false :error (str "Source file has Clojure syntax error: " (:error idx))}
      (if (= :list-forms op-kw)
        {:ok? true
         :op :list-forms
         :forms (mapv #(select-keys % [:kind :name :row :end-row]) (:forms idx))}
        (let [resolved (resolve-target-form (:forms idx) symbol occurrence)]
          (if-let [err (:error resolved)]
            {:ok? false :error err}
            (let [{:keys [start end row end-row kind name]} (:form resolved)]
              (if (= :read-form op-kw)
                {:ok? true
                 :op :read-form
                 :target {:kind kind :name name :row row :end-row end-row}
                 :form (subs s start end)}
                (let [snip-check (when (#{:replace-form :insert-after :insert-before} op-kw)
                                   (validate-clojure-snippet form))]
                  (if (and snip-check (not (:ok? snip-check)))
                    {:ok? false :error (:error snip-check)}
                    (let [clean-form (str/trimr (str (or form "")))
                          updated (case op-kw
                                    :replace-form
                                    (str (subs s 0 start) clean-form (subs s end))

                                    :insert-after
                                    (str (subs s 0 end) "\n\n" clean-form (subs s end))

                                    :insert-before
                                    (str (subs s 0 start) clean-form "\n\n" (subs s start))

                                    :delete-form
                                    (let [before (subs s 0 start)
                                          after (subs s end)
                                          after' (str/replace after #"^\r?\n\r?\n" "\n")]
                                      (str before after'))

                                    nil)]
                      (if (nil? updated)
                        {:ok? false :error (str "Unknown clj_edit op: " (clojure.core/name op-kw))}
                        (let [recheck (index-forms updated)]
                          (if-not (:ok? recheck)
                            {:ok? false :error (str "Refused: resulting file failed Clojure parse: " (:error recheck))}
                            {:ok? true
                             :op op-kw
                             :target {:kind kind :name name :row row :end-row end-row}
                             :content updated
                             :forms-count (count (:forms recheck))}))))))))))))))

(defn- arg [args k]
  (or (get args k) (get args (name k))))

(defn clj-edit!
  "Tool handler for `clj_edit`: structural top-level Clojure form inspection,
   editing, and atomic multi-file AST transactions (`op: \"tx\"`)."
  [args]
  (let [raw-path (arg args :path)
        op (or (arg args :op) "list_forms")
        op-kw (keyword (str/replace (str/lower-case (name op)) "_" "-"))
        sym (arg args :symbol)
        form (arg args :form)
        occ (arg args :occurrence)
        cwd (or (:cwd args) (System/getProperty "user.dir"))
        sid (:session/id args)]
    (if (= :tx op-kw)
      (let [res (ast-tx/apply-tx! apply-structural-edit
                                  {:edits (arg args :edits)
                                   :dry-run? (boolean (or (arg args :dry-run?) (arg args :dry_run)))
                                   :run-kondo? (not (false? (arg args :run-kondo?)))
                                   :cwd cwd
                                   :session-id sid
                                   :reload? (not (false? (arg args :reload?)))})]
        (if (:ok? res)
          (common/ok-result "clj_edit" (assoc (dissoc res :ok?) :op :tx))
          (common/error-result "clj_edit" (:error res) (assoc (dissoc res :ok? :error) :op :tx :executed? false))))
      (let [target (path/checked-read-path "clj_edit" raw-path)]
        (cond
          (= :error (:status target))
          target

          (and (not (#{:list-forms :read-form} op-kw)) (path/protected-write-path? target))
          (common/error-result "clj_edit"
                               (str "Refused: protected secret path: " raw-path)
                               {:path raw-path :executed? false})

          (path/binary-file? target)
          (common/error-result "clj_edit"
                               (str "Refused: binary file: " raw-path)
                               {:path raw-path :executed? false})

          :else
          (let [original (slurp (str target))
                res (apply-structural-edit original {:op op-kw :symbol sym :form form :occurrence occ})]
            (if-not (:ok? res)
              (common/error-result "clj_edit" (:error res) {:path (str target) :executed? false})
              (cond
                (= :list-forms op-kw)
                (common/ok-result "clj_edit" {:path (str target)
                                              :op :list-forms
                                              :forms (:forms res)
                                              :count (count (:forms res))})

                (= :read-form op-kw)
                (common/ok-result "clj_edit" {:path (str target)
                                              :op :read-form
                                              :target (:target res)
                                              :form (:form res)})

                :else
                (let [guard (knowledge/guard-write! (str target))]
                  (if (= :refused (:verdict guard))
                    (common/error-result "clj_edit"
                                         (str "edit refused by protection tier (" (name (:tier guard)) "): " raw-path)
                                         {:path (str target) :tier (:tier guard) :executed? false})
                    (let [updated (:content res)
                          bytes (count (.getBytes ^String updated "UTF-8"))]
                      (path-lock/with-path-lock
                        (str target)
                        (fn [_] (aio/write-atomic-file! target updated)))
                      (tool-file/evict-search-text-cache! target)
                      (when sid
                        (tool-file/mark-fully-read! sid target updated))
                      (let [reload-info (when-not (false? (arg args :reload?))
                                          (repl-ops/try-reload-file-ns! target cwd sid))]
                        (common/ok-result "clj_edit"
                                          (merge {:path (str target)
                                                  :op op-kw
                                                  :target (:target res)
                                                  :bytes bytes
                                                  :forms-count (:forms-count res)}
                                                 reload-info))))))))))))))

(def handlers
  {"clj_edit" clj-edit!})
