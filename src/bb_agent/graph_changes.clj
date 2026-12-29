(ns bb-agent.graph-changes
  "Compare complete source snapshots, never a display diff or the live graph cache."
  (:require [bb-agent.code-graph :as graph]
            [bb-agent.graph-architecture :as arch]
            [bb-agent.graph-history :as history]
            [bb-agent.kondo :as kondo]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]))

(defn- git [root & args]
  (:out (apply p/shell {:dir (str root) :out :string :err :string} "git" args)))

(defn- resolve-ref [root ref]
  (if (#{:index :worktree} ref) ref
      (str/trim (git root "rev-parse" "--verify" "--end-of-options" (str ref "^{commit}")))))

(defn- manifest [root ref]
  (let [listing (if (keyword? ref)
                  (git root "ls-files" "-sz" "--" "src" "test" "modules")
                  (git root "ls-tree" "-rz" ref "--" "src" "test" "modules"))]
    (into (sorted-map)
          (for [entry (str/split listing #"\x00")
                :let [[info path] (str/split entry #"\t" 2)]
                :when (and path (re-find #"\.(clj[cs]?|bb)$" path))
                :let [[mode a b] (str/split info #" ")]]
            (do (when-not (and (str/starts-with? mode "100")
                               (or (= a "blob") (= b "0")))
                  (throw (ex-info "Nonregular or unmerged source" {:path path})))
                [path (if (= a "blob") b a)])))))

(defn- blobs [root entries]
  ;; Batch by object ID, not file name. Payload lengths are bytes, not chars.
  (let [input (str/join "\n" (vals entries))
        data (:out (p/shell {:dir (str root) :in input :out :bytes :err :string}
                            "git cat-file --batch"))
        stream (java.io.ByteArrayInputStream. data)]
    (into {} (for [[path oid] entries]
               (let [header (loop [s ""]
                              (let [c (.read stream)]
                                (case c -1 nil 10 s (recur (str s (char c))))))
                     [id kind size] (str/split (or header "") #" ")]
                 (when-not (and (= oid id) (= kind "blob"))
                   (throw (ex-info "Missing source blob" {:path path})))
                 (let [text (String. (.readNBytes stream (parse-long size)) "UTF-8")]
                   (when-not (= 10 (.read stream)) (throw (ex-info "Short blob" {})))
                   [path text]))))))

(defn- sources [root ref]
  (let [entries (manifest root ref)]
    (if (= :worktree ref)
      (into {} (for [path (keys entries) :let [file (fs/path root path)]
                     :when (fs/exists? file {:nofollow-links true})]
                 (do (when-not (and (fs/regular-file? file) (= file (fs/real-path file)))
                       (throw (ex-info "Unsafe source path" {:path path})))
                     [path (slurp (str file))])))
      (if (seq entries) (blobs root entries) {}))))

(defn- analysis [files]
  (when (seq files)
    (fs/with-temp-dir [dir {}]
      (let [dir (fs/real-path dir)]
        (doseq [[path text] files]
          (when-not (and (re-find #"^(?:modules/[^/]+/)?(?:src|test)/" path)
                         (= path (str (fs/normalize path))))
            (throw (ex-info "Invalid source path" {})))
          (let [file (fs/path dir path)]
            (fs/create-dirs (fs/parent file))
            (spit (str file) text)))
        (let [{:keys [out exit]} (p/shell {:dir (str dir) :out :string :err :string :continue true}
                                         (kondo/bin!) "--config-dir" (str dir) "--cache" "false"
                                         "--config" "{:output {:format :edn :analysis true}}"
                                         "--lint" ".")
              {:keys [analysis findings summary]} (edn/read-string out)]
          (when-not (and (#{0 2 3} exit) analysis (= (count files) (:files summary))
                         (not-any? #(= :syntax (:type %)) findings))
            (throw (ex-info "Incomplete source analysis" {})))
          analysis)))))

(defn- form-text [lines {:keys [row col end-row end-col]}]
  (let [rows (subvec lines (dec row) end-row)]
    (subs (str/join "\n" (update rows (dec (count rows)) subs 0 (dec end-col))) (dec col))))

(defn snapshot
  "Build reusable edit evidence from {relative-source-path source-text}."
  [files]
  (let [{:keys [var-definitions var-usages namespace-usages]} (analysis files)
        lines (update-vals files str/split-lines)
        path #(str (fs/normalize (:filename %)))
        defs (for [{:keys [ns name row end-row] :as d} var-definitions
                   :let [file (path d)]]
               [(str ns "/" name) {:file file :row row :end end-row
                                   :text (form-text (lines file) d)}])
        edges (for [{:keys [from from-var to name]} var-usages
                    :when (and from-var to (not= :clj-kondo/unknown-namespace to))]
                [(str from "/" from-var) (str to "/" name)])]
    {:test-files (filter #(re-find #"(?:^|/)test/" %) (keys files))
     :defs (into {} defs) :edges (set edges)
     :calls (set (for [{:keys [from from-var to name arity]} var-usages
                       :when (and from-var to (some? arity))]
                   [(str from "/" from-var) (str to "/" name)]))
     :ambiguous? (not= (count defs) (count (set defs)))
     :tests (set (for [{:keys [to] :as u} namespace-usages
                       :when (re-find #"(?:^|/)test/" (path u))]
                   [(str to) (path u)]))}))

(defn- ordered [xs] (vec (sort (set xs))))

(defn planning-capsule [snap targets]
  (let [targets (set targets)
        callers (ordered (for [[caller target] (:edges snap) :when (targets target)] caller))
        impacted (into targets callers)
        namespaces (set (map #(first (str/split % #"/" 2)) impacted))]
    {:targets (ordered targets) :affected-callers callers
     :affected-tests (ordered (concat (for [[n file] (:tests snap) :when (namespaces n)] file)
                                      (for [id impacted :let [f (get-in snap [:defs id :file])]
                                            :when (and f (re-find #"(?:^|/)test/" f))] f)))}))

(defn- rename-key [d]
  (str/replace-first (:text d) #"^(\(def[^\s]*\s+)[^\s\[()]+" "$1_"))

(defn- ranking-graph [{:keys [defs edges tests test-files cochanges]}]
  {:defs defs :cochanges cochanges
   :in (reduce (fn [m [x y]] (if (defs x) (update m y (fnil conj (sorted-set)) x) m)) {} edges)
   :tests (reduce (fn [m [n f]] (update m f (fnil conj #{}) n)) (zipmap test-files (repeat #{})) tests)})

(defn change-capsule [before after]
  (let [a (:defs before) b (:defs after)
        old (set (keys a)) new (set (keys b)) common (set/intersection old new)
        removed (set/difference old new) added (set/difference new old)
        lost (group-by #(rename-key (a %)) removed)
        gained (group-by #(rename-key (b %)) added)
        changed (fn [k] (ordered (filter #(not= (k (a %)) (k (b %))) common)))
        moved (changed :file) modified (changed :text)
        plus (set/difference (:edges after) (:edges before))
        minus (set/difference (:edges before) (:edges after))
        ids (ordered (concat added removed modified moved (map first (concat plus minus))))
        location #(some-> % (dissoc :text))
        plans (map #(planning-capsule % ids) [before after])]
    (merge (arch/drift before after (set (concat added removed modified moved)))
           {:added (ordered added) :removed (ordered removed) :modified modified :moved moved
     :possible-renames (ordered (for [[body [from :as xs]] lost :let [ys (gained body)]
                                      :when (= 1 (count xs) (count ys))] [from (first ys)]))
     :locations (into (sorted-map) (for [id ids] [id {:before (location (a id)) :after (location (b id))}]))
     :new-dependencies (ordered plus) :removed-dependencies (ordered minus)
     :affected-callers (ordered (mapcat :affected-callers plans))
     :affected-tests (ordered (mapcat :affected-tests plans))
     :recommended-tests (->> [before after]
                             (mapcat #(graph/recommendations (ranking-graph %) ids))
                             (sort-by (juxt (comp - :score) :file)) (map :file) distinct
                             (take (graph/test-budget (merge a b) ids)) vec)
     :coverage {:complete? (not-any? :ambiguous? [before after])
                :scope :static-definitions-and-direct-usages
                :duplicate-definitions? (boolean (some :ambiguous? [before after]))}})))

(defn analyze
  "Tracked root and module src/test only. :truncated? describes display input, never used as evidence."
  [{:keys [root mode baseline candidate truncated?] :or {root "." mode :combined}}]
  (let [metadata {:mode mode :baseline baseline :candidate candidate
                  :display-truncated? (boolean truncated?) :source :tracked-snapshots}]
    (try
      (let [root (fs/real-path root)
            [left right] (case mode
                           :combined ["HEAD" :worktree]
                           :staged ["HEAD" :index]
                           :unstaged [:index :worktree]
                           :release [(or baseline (throw (ex-info "Missing release baseline" {})))
                                     (or candidate "HEAD")])
            a (resolve-ref root left) b (resolve-ref root right)
            old (sources root a) new (sources root b)
            files (ordered (filter #(not= (old %) (get new %)) (concat (keys old) (keys new))))]
        (merge metadata {:baseline a :candidate b :files files}
               (if (seq files) (let [links (history/available root (if (= a :index) "HEAD" a))]
                              (change-capsule (assoc (snapshot old) :cochanges links)
                                              (assoc (snapshot new) :cochanges links)))
                   (change-capsule (snapshot {}) (snapshot {})))))
      (catch Exception _
        (assoc metadata :coverage {:complete? false :reason (if (and (= mode :release) (not baseline))
                                                              :baseline-required :comparison-unavailable)})))))

(defn release-advice
  ([] (release-advice {:baseline (System/getenv "THESEUS_RELEASE_BASELINE")
                       :candidate (or (System/getenv "THESEUS_RELEASE_CANDIDATE") "HEAD")}))
  ([opts]
   (let [report (analyze (assoc opts :mode :release))
         details (dissoc report :locations)]
     (assoc (update-vals details #(if (vector? %) (vec (take 10 %)) %))
            :counts (into {} (for [[k v] details :when (vector? v)] [k (count v)]))
            :sample-truncated? (boolean (some #(and (vector? %) (> (count %) 10)) (vals details)))))))
