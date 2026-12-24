(ns bb-agent.graph-advice
  "Bounded automatic delivery. Cold builds may finish later; never delay tool delivery beyond the hint budget."
  (:require [babashka.fs :as fs]
            [bb-agent.graph-changes :as changes]
            [bb-agent.graph-history :as history]
            [bb-agent.code-graph :as graph]
            [clojure.string :as str]))

(defonce ^:private counts (atom {}))
(defn metrics [] @counts)
(defn- record! [k n] (swap! counts update k (fnil + 0) n))

(defn- rank [{:keys [defs in]} id]
  (let [{:keys [file row]} (defs id)
        external (remove #(= file (:file (defs %))) (get in id))]
    [(- (count (distinct (map #(:file (defs %)) external))))
     (- (count external)) (- (count (get in id))) row id]))

(defn focus [g ranges]
  (let [groups (for [[path lo hi] ranges]
                 (->> (:defs g)
                      (keep (fn [[id {:keys [file row end]}]]
                              (when (and (= path file) (<= row hi) (<= lo (or end row))) id)))
                      (map #(rank g %)) sort (take 3) (map peek)))]
    ;; One seat per range before second choices.
    (->> (range 3) (mapcat (fn [i] (keep #(nth % i nil) groups))) distinct (take 12) vec)))

(defn- scope [{:keys [path start-line end-line error]}]
  (when (and (not error) (string? path) (re-find #"\.(?:cljc?|cljs|bb)$" path) (fs/exists? path))
    (let [p (fs/real-path path)]
      (when-let [root (first (filter #(fs/exists? (fs/path % ".git"))
                                    (take-while some? (iterate fs/parent (fs/parent p)))))]
        [root [(str (fs/relativize root p)) (or start-line 1) (or end-line Long/MAX_VALUE)]]))))

(defn- sample [g ids]
  (let [near #(->> ids (mapcat (get g % {})) distinct (take 4) vec)
        files (distinct (keep #(get-in g [:defs % :file]) (mapcat (:in g {}) ids)))
        tests (vec (take 3 (filter #(re-find #"(?:^|/)test/" %) files)))]
    {:vars ids :callers (near :in) :callees (near :out)
     :affected (vec (take 4 files)) :tests tests
     :test-evidence (mapv (constantly :direct-reference) tests)
     :coverage "Static direct references only; keep all gates."}))

(def ^:dynamic *delivery* nil)
(defn delivery [] (atom {:seen #{} :remaining 8192 :snapshots {}}))

(defn- snapshot [root]
  (if-not *delivery* (graph/index root)
    (let [build (delay (graph/index root))]
      @(get-in (swap! *delivery* update-in [:snapshots root] #(or % build))
               [:snapshots root]))))

(defn- reserve! [hint n]
  (if-not *delivery* :delivered
    (let [[before after] (swap-vals! *delivery*
                                     (fn [{:keys [seen remaining] :as state}]
                                       (if (or (seen hint) (> n remaining)) state
                                           (assoc state :seen (conj seen hint) :remaining (- remaining n)))))]
      (cond (not= before after) :delivered
            ((:seen before) hint) :duplicate
            :else :budget))))

(defn- read-hints [scopes]
  (let [ids (mapcat (fn [[root entries]]
                      (let [g (snapshot root) selected (focus g (map second entries))]
                        (when (seq selected) [(sample g selected)])))
                    (group-by first scopes))]
    (when (seq ids)
      (if (next ids) {:repositories (vec ids)} (first ids)))))

(defn- deliver-advice [result wait-ms build]
  (try
    (let [start (System/nanoTime)
          hint (deref (future (build)) (min 75 wait-ms) :timeout)
          n (count (pr-str hint))
          outcome (cond (= hint :timeout) :timeout (nil? hint) :empty
                        (> n 2048) :oversize :else (reserve! hint n))]
      (record! :elapsed-us (quot (- (System/nanoTime) start) 1000))
      (record! outcome 1)
      (case outcome
        :delivered (do (record! :chars n) (assoc result :code-graph hint))
        :timeout (with-meta result (assoc (meta result) :code-graph/fallback :timeout))
        result))
    (catch Exception _ (record! :failed 1) result)))

(defn- plan-hint [root steps]
  (let [{:keys [defs in tests] :as g} (snapshot root)
        targets (->> steps (mapcat (fn [step]
                                  (let [text (str (if (map? step) (:title step) step))
                                        tokens (set (str/split text #"[\s,`]+"))]
                                    (for [[id {:keys [file]}] defs
                                          :when (or (tokens id) (tokens file))] id))))
                     distinct sort (take 12))]
    (when (seq targets)
      (assoc (changes/planning-capsule
       {:defs defs :edges (for [id targets caller (get in id)] [caller id])
        :tests (for [[file imports] tests n imports] [n file])} targets)
             :recommended-tests (mapv :file (graph/recommendations
                                             (assoc g :cochanges (when (seq tests) (history/available root "HEAD"))) targets))))))

(defn advise-plan [result root steps]
  (if (some #(str/includes? (str %) "/") steps)
    (deliver-advice result 30 #(plan-hint (or root ".") steps)) result))

(defn- diff-hint [{:keys [cwd staged]}]
  (let [mode (if staged :staged :unstaged)
        report (changes/analyze {:root cwd :mode mode})]
    (assoc (select-keys report [:added :removed :modified :moved :affected-callers :affected-tests :recommended-tests :status :coverage
                                     :contract-review :new-core-to-module-calls
                                     :removed-core-to-module-calls])
           :mode mode :scope :repository)))

(defn advise [tool result wait-ms]
  (if-not (= :ok (:status result)) result
    (case tool
      "git_diff" (if (and (:cwd result) (not (:ref result)) (not (:path result))
                          (seq (:stdout result)))
                   (deliver-advice result wait-ms #(diff-hint result)) result)
      "read_file" (deliver-advice result wait-ms
                           #(read-hints (distinct (keep scope (or (seq (:files result)) [result])))))
      result)))
