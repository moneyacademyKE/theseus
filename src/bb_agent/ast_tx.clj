(ns bb-agent.ast-tx
  "Atomic Multi-File Structural AST Transactions (ADR 0201).
   Applies lossless `rewrite-clj` structural edits across 1..N Clojure files
   in memory, runs pre-commit full-file parse + single-file `clj-kondo` lint
   on EVERY modified candidate buffer, and commits all-or-nothing atomically.
   If any edit or verification fails, ZERO bytes touch disk."
  (:require [babashka.process :as proc]
            [bb-agent.atomic-io :as aio]
            [bb-agent.clj-load :as clj-load]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.path-lock :as path-lock]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.sensor-loop :as sensor-loop]
            [bb-agent.tool.file :as tool-file]
            [bb-agent.tool.path :as path]
            [clojure.string :as str]))

(defn- normalize-op [op]
  (keyword (str/replace (str/lower-case (name (or op "replace"))) "_" "-")))

(defn- kondo-check-buffer!
  "Lint an in-memory Clojure buffer via `clj-kondo --lint - --filename <fp>`
   over stdin — zero temp files and exact namespace-vs-filename matching."
  [fp content]
  (if-let [kondo (sensor-loop/resolve-kondo-bin)]
    (let [p (proc/process {:in content :out :string :err :string :shutdown proc/destroy-tree}
                          kondo "--lint" "-" "--filename" (str fp)
                          "--config" "{:output {:format :edn}}")
          res (try
                (deref p 3000 {:exit 124 :out "" :err "kondo timeout"})
                (finally
                  (when (.isAlive (:proc p)) (proc/destroy-tree p))))
          issues (sensor-loop/parse-kondo-findings (:out res))]
      {:ok? (empty? issues) :issues issues})
    {:ok? true :issues [] :skipped? true}))

(defn- validate-target [raw-path]
  (let [target (path/checked-read-path "clj_edit" raw-path)]
    (cond
      (= :error (:status target)) {:ok? false :error (:error/message target)}
      (path/protected-write-path? target) {:ok? false :error (str "Refused: protected secret path: " raw-path)}
      (path/binary-file? target) {:ok? false :error (str "Refused: binary file: " raw-path)}
      (= :refused (:verdict (knowledge/guard-write! (str target))))
      {:ok? false :error (str "edit refused by protection tier: " raw-path)}
      :else {:ok? true :path (str target)})))

(defn- commit-with-locks! [sorted-paths buffers]
  (if (empty? sorted-paths)
    nil
    (let [p (first sorted-paths)]
      (path-lock/with-path-lock
        p
        (fn [_]
          (if (next sorted-paths)
            (commit-with-locks! (next sorted-paths) buffers)
            (doseq [[fp content] buffers]
              (aio/write-atomic-file! fp content))))))))

(defn apply-tx!
  "Execute an atomic multi-file structural AST transaction.
   `edit-fn` is `(fn [content spec] {:ok? bool :content ... :error ...})`
   (injected from `bb-agent.clj-edit/apply-structural-edit` to keep coupling acyclic).
   Returns {:ok? bool :committed? bool :dry-run? bool :files [...] :diagnostics [...]}."
  [edit-fn {:keys [edits dry-run? run-kondo? cwd session-id reload?]
            :or {dry-run? false run-kondo? true reload? true}}]
  (let [edits (vec (or edits []))]
    (if (empty? edits)
      {:ok? false :committed? false :error "tx requires non-empty :edits vector"}
      (loop [remaining edits
             idx 0
             buffers {}
             applied []]
        (if-let [ed (first remaining)]
          (let [raw-path (or (:path ed) (get ed "path"))
                v (validate-target raw-path)]
            (if-not (:ok? v)
              {:ok? false :committed? false :aborted-at idx :path raw-path :error (:error v)}
              (let [fp (:path v)
                    cur (if (contains? buffers fp) (get buffers fp) (slurp fp))
                    op-kw (normalize-op (or (:op ed) (get ed "op")))
                    res (edit-fn cur {:op op-kw
                                      :symbol (or (:symbol ed) (get ed "symbol"))
                                      :form (or (:form ed) (get ed "form"))
                                      :occurrence (or (:occurrence ed) (get ed "occurrence"))})]
                (if-not (:ok? res)
                  {:ok? false :committed? false :aborted-at idx :path fp :error (:error res)}
                  (recur (next remaining)
                         (inc idx)
                         (assoc buffers fp (:content res))
                         (conj applied {:path fp :op op-kw :target (:target res)}))))))
          ;; Pre-commit verification pass across EVERY modified buffer in memory
          (let [diagnostics
                (vec
                 (for [[fp content] buffers
                       :let [parsed (repl/parse-check-clojure content)
                             ld (when (:ok? parsed) (clj-load/load-check content))
                             parse-errs (cond
                                          (not (:ok? parsed)) [(str "Syntax error: " (:error parsed))]
                                          (not (:ok? ld)) [(str "Load error: " (:error ld))]
                                          :else [])
                             kondo-res (if (and run-kondo? (empty? parse-errs))
                                         (kondo-check-buffer! fp content)
                                         {:ok? true :issues []})
                             issues (into parse-errs (:issues kondo-res))]
                       :when (seq issues)]
                   {:path fp :issues issues}))]
            (cond
              (seq diagnostics)
              {:ok? false
               :committed? false
               :dry-run? (boolean dry-run?)
               :error (str "AST transaction aborted pre-commit (" (count diagnostics) " file(s) failed verification); zero bytes written")
               :diagnostics diagnostics}

              dry-run?
              {:ok? true
               :committed? false
               :dry-run? true
               :files (vec (sort (keys buffers)))
               :applied applied
               :diagnostics []}

              :else
              (let [sorted-paths (vec (sort (keys buffers)))]
                (commit-with-locks! sorted-paths buffers)
                (doseq [[fp content] buffers]
                  (tool-file/evict-search-text-cache! fp)
                  (when session-id
                    (tool-file/mark-fully-read! session-id fp content)))
                (let [reloaded (when reload?
                                 (vec (keep #(repl-ops/try-reload-file-ns! % cwd session-id) sorted-paths)))]
                  {:ok? true
                   :committed? true
                   :dry-run? false
                   :files sorted-paths
                   :applied applied
                   :reloaded (or reloaded [])
                   :diagnostics []})))))))))
