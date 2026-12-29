(ns bb-agent.beads-ledger
  "Rendering and git custody for `.beads/tasks.edn`.

   Two defects live here. The ledger was serialized as one EDN blob with no
   trailing newline, so every status flip rewrote a single enormous line: a diff
   was an unreviewable wall, and a touched ledger was easy to leave uncommitted
   (ten commits a day touching it, most of them left dirty). One bead per line
   means a diff names the bead and the field that actually changed, and taking
   custody inside the same transition means no caller has to remember a
   follow-up git add.

   Custody is deliberately narrow: only the ledger path is ever staged or
   committed, so a dirty tree someone else left behind can never ride into a
   task commit. A repo that ignores `.beads/` (bloodunison's own `.gitignore`)
   is left alone rather than having a private task queue force-added into git."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def rel-path ".beads/tasks.edn")

(def ^:dynamic *commit-ledger?*
  "Bind false to write the ledger without taking git custody of it: for tests,
   and for any caller that owns its own commit policy."
  true)

(defn- warn!
  "Surface a custody failure where it cannot be mistaken for a result. stdout
   carries command output, so a lane that could not do what the transition
   implied speaks on stderr instead of vanishing silently."
  [s]
  (let [line (str "bb beads: " s)]
    (try
      (-> (System/getErr) (.println line))
      (catch Throwable _ nil))))

(defn serialize-store
  "Render a store as EDN with exactly one bead per line, oldest first, newline
   terminated. Deterministic: equal content always renders equal bytes, so an
   unchanged ledger never shows up as a diff."
  [store]
  (let [beads (:beads store)
        ids (->> (keys beads)
                 (sort-by (fn [i] [(or (get-in beads [i :created-at]) "") (str i)])))]
    (str "{:beads {\n"
         (apply str (map (fn [i] (str " " (pr-str i) " " (pr-str (get beads i)) "\n")) ids))
         "}}\n")))

(defn- read-edn-once
  "Parse ledger text, reporting a bad read as data rather than throwing through
   a daemon's task plane."
  [raw]
  (try
    (edn/read-string raw)
    (catch Exception e
      {:parse-error (ex-message e)})))

(defn parse-store
  "Read ledger text back into a store. Returns nil for blank, corrupt, or
   non-store data so callers fall back to their own default rather than trusting
   a shape they did not ask for."
  [text]
  (let [raw (str text)]
    (when-not (str/blank? raw)
      (let [d (read-edn-once raw)]
        (when (and (map? d) (map? (:beads d))) d)))))

(defn- changed-verbs
  "The observable differences between two stores, as short reviewable verbs."
  [before after]
  (let [bb (or (:beads before) {})
        ab (or (:beads after) {})
        adds (keep (fn [[k _]] (when-not (contains? bb k) (str k " add")))
                   (sort-by key ab))
        edits (keep (fn [[k v]]
                      (when (and (contains? bb k) (not= v (get bb k)))
                        (let [fields (sort (remove #(= (get-in bb [k %]) (get v %)) (keys v)))
                              ;; A claim moves status, owner and lease together;
                              ;; the commit is about the status, not the alphabet.
                              field (or (some #{:status} fields) (first fields))]
                          (if field
                            (str k " edit-" (name field)
                                 (when (= :status field) (str " " (name (:status v)))))
                            (str k " edit")))))
                    (sort-by key ab))
        drops (keep (fn [[k _]] (when-not (contains? ab k) (str k " remove")))
                    (sort-by key bb))]
    (concat adds edits drops)))

(defn commit-subject
  "Derive a commit subject from the data that changed, so a commit cannot claim
   a verb the ledger did not perform. nil when nothing observable changed."
  [before after]
  (when-let [vs (seq (changed-verbs before after))]
    (str "beads: " (str/join ", " vs))))

(defn- git
  "Run git in `ws`, never throwing on a non-zero exit: an absent repo, an unborn
   branch or an ignored path is a verdict, not an exception."
  [ws & args]
  (try
    (let [r (apply p/sh {:dir (str ws) :out :string :err :string :continue true}
                   "git" args)]
      {:exit (or (:exit r) -1)
       :out (str/trimr (or (:out r) ""))
       :err (str/trimr (or (:err r) ""))})
    (catch Throwable e
      {:exit -1 :out "" :err (str (ex-message e))})))

(defn- work-tree? [ws] (zero? (:exit (git ws "rev-parse" "--is-inside-work-tree"))))
(defn- ignored? [ws path] (zero? (:exit (git ws "check-ignore" "-q" "--" path))))
(defn- tracked? [ws path] (zero? (:exit (git ws "ls-files" "--error-unmatch" "-q" "--" path))))
(defn- has-head? [ws] (zero? (:exit (git ws "rev-parse" "--verify" "HEAD"))))

(defn committable?
  "Whether this workspace lets us take git custody of the ledger, and why not.
   A repo that ignores `.beads/` is not an error — it is that repo's own choice,
   and force-adding would publish a private task queue."
  [ws path]
  (cond
    (not (work-tree? ws)) {:ok? false :reason :not-a-git-work-tree}
    (ignored? ws path) {:ok? false :reason :ledger-ignored}
    (not (has-head? ws)) {:ok? false :reason :unborn-head}
    :else {:ok? true :reason (if (tracked? ws path) :tracked :new-file)}))

(defn commit-ledger!
  "Commit `path` as part of the transition that just wrote it. Returns a receipt
   map and never stages, commits, or amends any other path: `commit --only`
   scopes the commit to the ledger even when the index holds someone else's
   work."
  ([ws path] (commit-ledger! ws path nil nil))
  ([ws path before after]
   (if-not *commit-ledger?*
     {:phase :skipped :reason :custody-disabled}
     (let [{:keys [ok? reason]} (committable? ws path)]
       (if-not ok?
         (do (when (= :unborn-head reason) (warn! (str "ledger not committed, " (name reason))))
             {:phase :skipped :reason reason})
         (let [subj (or (commit-subject before after) "beads: render ledger")]
           (when (= :new-file reason) (git ws "add" "--" path))
           (let [r (git ws "commit" "--only" "-q" "-m" subj "--" path)
                 msg (str/trim (str (:err r) " " (:out r)))]
             (cond
               (zero? (:exit r))
               (let [sha (:out (git ws "rev-parse" "--short" "HEAD"))]
                 (println (str "ledger committed " sha " | " subj))
                 {:phase :committed :sha sha :subject subj})

               (re-find #"nothing to commit|no changes added" msg)
               {:phase :skipped :reason :nothing-to-commit}

               :else
               (do (warn! (str "ledger commit failed: " msg))
                   {:phase :error :reason :commit-failed :message msg})))))))))

(defn migrate-file!
  "Re-render an existing single-blob ledger into the one-bead-per-line shape.
   Idempotent, and refuses to rewrite content it cannot parse rather than
   replacing data it does not understand."
  [path]
  (let [raw (when (fs/exists? path) (slurp path))
        store (when raw (parse-store raw))]
    (cond
      (nil? raw) {:phase :refused :reason :no-ledger :path (str path)}
      (nil? store) {:phase :refused :reason :unparseable :path (str path)}
      :else (let [txt (serialize-store store)]
              (if (= raw txt)
                {:phase :unchanged :lines (count (str/split-lines txt))}
                (do (aio/write-private-file! path txt)
                    (aio/invalidate-edn-cache! path)
                    {:phase :migrated
                     :lines (count (str/split-lines txt))
                     :beads (count (:beads store))}))))))
