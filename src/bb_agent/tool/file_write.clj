(ns bb-agent.tool.file-write
  "write_file: single and batch writes, plus the batch verify-command runner.

   Split out of bb-agent.tool.file-io (bd-366c) so each module owns one concern
   and stays inside the 500 LOC ceiling without an exemption. Read-state tracking
   and syntax checking stay in file-io as the single owner; this namespace calls
   them through `fio`."
  (:require [babashka.fs :as fs]
            [babashka.process :as bp]
            [bb-agent.atomic-io :as aio]
            [bb-agent.brain-verify :as bv]
            [bb-agent.knowledge :as knowledge]
            [bb-agent.path-lock :as path-lock]
            [bb-agent.platform :as platform]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.file-io :as fio]
            [bb-agent.tool.file-search :as search]
            [bb-agent.tool.path :as path]
            [clojure.string :as str]))

(defn- write-file-unguarded
  [target content bytes append? create-dirs? snapshot args]
  (path-lock/with-path-lock
    (str target)
    (fn [_]
      (when-let [parent (fs/parent target)]
        (when (or create-dirs? append?)
          (fs/create-dirs parent)))
      (if append?
        (spit (str target) content :append true)
        (aio/write-atomic-file! target content))))
  (search/evict-search-text-cache! target)
  (let [final-text (if append? (slurp (str target)) content)
        _ (when-let [sid (:session/id args)]
            (fio/mark-fully-read! sid target final-text))
        append-seam (when append?
                      (let [lines (str/split-lines (str final-text))]
                        {:total-lines (count lines)
                         :tail-lines (vec (take-last 3 lines))}))
        vcmd (or (:verify_cmd args) (get args "verify_cmd"))
        vcwd (or (:cwd args) (str (fs/parent target)) (System/getProperty "user.dir"))
        verify-res (when (and (string? vcmd) (not (str/blank? vcmd)))
                     ((requiring-resolve 'bb-agent.tool.process/run-verify-cmd!) vcmd vcwd 60000))]
    (merge (common/ok-result "write_file"
                             (cond-> {:path (str target)
                                      :bytes bytes
                                      :append? (boolean append?)}
                               append-seam (merge append-seam)
                               verify-res (assoc :verify verify-res)))
           (when snapshot {:snapshot snapshot}))))

(declare write-file!)

(defn- extract-item-path
  "Return the first non-blank string path across common path key aliases."
  [m]
  (when (map? m)
    (some (fn [k]
            (let [v (get m k)]
              (when (and (string? v) (not (str/blank? v)))
                v)))
          [:path :file :file_path :filepath "path" "file" "file_path" "filepath"])))

(defn- extract-item-content
  "Return the first present content string across common content key aliases."
  [m]
  (when (map? m)
    (some (fn [k]
            (when (contains? m k)
              (let [v (get m k)]
                (when (some? v) (str v)))))
          [:content :text "content" "text"])))

(defn- first-present [m ks]
  (reduce (fn [_ k]
            (when (and (map? m) (contains? m k))
              (reduced [true (get m k)])))
          [false nil]
          ks))

(defn- resolve-batch-opt [item args ks]
  (let [[found? v] (first-present item ks)]
    (if found?
      v
      (second (first-present args ks)))))

(defn- resolve-item-path [item-path cwd]
  (if (and (string? item-path)
           (string? cwd)
           (not (str/blank? cwd))
           (not (fs/absolute? item-path))
           (not (str/starts-with? item-path "~")))
    (str (fs/path cwd item-path))
    item-path))

(defn- run-batch-verify-cmd!
  "Run `:verify_cmd` once after a successful multi-file batch write with a 30s
   timeout in `vcwd`, returning {:verify/exit :verify/ok? :verify/ms :verify/output}."
  [vcmd vcwd]
  (when (and (string? vcmd) (not (str/blank? vcmd)))
    (let [t0 (System/nanoTime)
          dir (or vcwd (System/getProperty "user.dir"))
          argv (platform/shell-argv vcmd)
          fut (future
                (try
                  (apply bp/shell {:out :string :err :string :continue true :dir dir} argv)
                  (catch Throwable t
                    {:exit -1 :out "" :err (str (.getMessage t))})))
          res (deref fut 30000 ::timeout)
          ms (max 0 (long (/ (- (System/nanoTime) t0) 1000000)))]
      (if (= ::timeout res)
        (do
          (future-cancel fut)
          {:verify/exit -1
           :verify/ok? false
           :verify/ms ms
           :verify/output "verify_cmd timed out after 30000ms"})
        (let [exit-code (long (or (:exit res) 1))
              out-s (str (or (:out res) ""))
              err-s (str (or (:err res) ""))
              combined (str/trim (str out-s
                                      (when (and (not (str/blank? out-s))
                                                 (not (str/blank? err-s)))
                                        "\n")
                                      err-s))
              capped (if (> (count combined) 4000)
                       (str (subs combined 0 4000) " ...[capped]")
                       combined)]
          {:verify/exit exit-code
           :verify/ok? (zero? exit-code)
           :verify/ms ms
           :verify/output capped})))))

(defn- write-files-batch! [args files]
  (let [items (vec (take 12 files))]
    (if (empty? items)
      (common/error-result "write_file" "write_file :files must be a non-empty array of file objects" {})
      (loop [idx 0
             rem items
             acc []]
        (if (empty? rem)
          (let [vcmd (or (:verify_cmd args) (get args "verify_cmd"))
                vcwd (or (:cwd args) (get args "cwd") (System/getProperty "user.dir"))
                verify-info (run-batch-verify-cmd! vcmd vcwd)]
            (common/ok-result
             "write_file"
             (cond-> {:batch? true
                      :count (count acc)
                      :files acc}
               verify-info (merge verify-info))))
          (let [item (first rem)]
            (if-not (map? item)
              (let [res (common/error-result "write_file"
                                             "Every item in write_file :files must be a file object"
                                             {:index idx})]
                (common/error-result
                 "write_file"
                 (str "Batch write failed on item #" idx ": " (:error/message res))
                 {:batch? true
                  :failed-index idx
                  :applied acc
                  :failed res}))
              (let [raw-path (extract-item-path item)
                    item-cwd (resolve-batch-opt item args [:cwd "cwd"])
                    item-path (resolve-item-path raw-path item-cwd)
                    item-content (extract-item-content item)
                    create-dirs? (resolve-batch-opt item args [:create-dirs? :create_dirs "create-dirs?" "create_dirs"])
                    append? (resolve-batch-opt item args [:append? :append "append?" "append"])
                    sid (resolve-batch-opt item args [:session/id])
                    item-args (-> item
                                  (dissoc :files "files" :verify_cmd "verify_cmd"
                                          :file :file_path :filepath "path" "file" "file_path" "filepath"
                                          :text "content" "text"
                                          :create_dirs "create-dirs?" "create_dirs"
                                          :append "append?" "append" "cwd")
                                  (assoc :path item-path
                                         :content (or item-content "")
                                         :create-dirs? (boolean create-dirs?)
                                         :append? (boolean append?))
                                  (cond-> item-cwd (assoc :cwd item-cwd)
                                          sid (assoc :session/id sid)))
                    res (write-file! item-args)]
                (if (= :error (:status res))
                  (common/error-result
                   "write_file"
                   (str "Batch write failed on " (or raw-path item-path (str "item #" idx)) ": " (:error/message res))
                   {:batch? true
                    :failed-index idx
                    :applied acc
                    :failed res})
                  (let [row (cond-> (select-keys res [:path :status :bytes :append?])
                              (:snapshot res) (assoc :snapshot (:snapshot res))
                              (:total-lines res) (assoc :total-lines (:total-lines res)))]
                    (recur (inc idx) (rest rem) (conj acc row))))))))))))

(defn write-file! [{:keys [path file content append? create-dirs?] :as args}]
  (let [batch-files (cond
                      (sequential? (:files args)) (:files args)
                      (sequential? (get args "files")) (get args "files")
                      :else nil)]
    (if (some? batch-files)
      (write-files-batch! args batch-files)
      (let [path (or path file)
            sid (:session/id args)
            target (path/checked-write-path "write_file" path)
            content (or content "")
            bytes (count (.getBytes content "UTF-8"))]
        (cond
          (= :error (:status target)) target

          (path/protected-write-path? target)
          (common/error-result "write_file"
                               (str "Refused: protected secret path: " path)
                               {:path path :executed? false})

          (and sid
               (not append?)
               (fs/exists? target)
               (not (fio/was-fully-read? sid target)))
          (common/error-result "write_file"
                               (str "Refused: existing file was not read in full this session (" path
                                    "). Call read_file for the full file first, or use edit_file / append?=true.")
                               {:path path :executed? false})

          (and sid
               (not append?)
               (fs/exists? target)
               (fio/externally-modified? sid target))
          (common/error-result "write_file"
                               (str "Refused: file was modified externally since your last read_file (" path
                                    "). Re-read the file first before overwriting.")
                               {:path path :executed? false :stale-read? true})

          (> bytes common/max-write-bytes)
          (common/error-result "write_file"
                               (str "Content too large for write_file: " path)
                               {:path path :max/bytes common/max-write-bytes :bytes bytes})

          :else
          (let [bv-res (when-not append? (bv/check-brain-write target content))
                syn (when (and (not append?) (or (nil? bv-res) (:ok? bv-res)))
                      (fio/syntax-check-content path content))]
            (cond
              (and bv-res (not (:ok? bv-res)))
              (common/error-result "write_file"
                                   (:reason bv-res)
                                   {:path path :executed? false :missing (:missing bv-res)})

              (and syn (not (:ok? syn)))
              (common/error-result "write_file"
                                   (str "Refused: invalid " (:kind syn) " syntax in " path ": " (:error syn))
                                   {:path path :executed? false})

              :else
              (let [guard (knowledge/guard-write! path)]
                (if (= :refused (:verdict guard))
                  (common/error-result "write_file"
                                       (str "write refused by protection tier ("
                                            (name (:tier guard)) "): " path)
                                       {:path path :tier (:tier guard)})
                  (let [res (write-file-unguarded target content bytes append? create-dirs?
                                                  (:snapshot guard) args)]
                    (when (and sid (not append?) (= :ok (:status res)))
                      (fio/mark-fully-read! sid target content))
                    (if (and (not append?) (= :ok (:status res)) (repl/clojure-file? target))
                      (merge res (repl-ops/try-reload-file-ns!
                                  target
                                  (or (:cwd args) (System/getProperty "user.dir"))
                                  sid))
                      res)))))))))))
