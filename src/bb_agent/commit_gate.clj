(ns bb-agent.commit-gate
  "Deterministic pre-commit veto gates (bd-a1d3).

   brain/knowledge/code-standards.md section 15 and class-of-defect-repair.md
   step 5 both say a bug fix must be replayed against the unfixed code and
   watched go red. That rule has lived entirely in prose for as long as this
   repo has had witnesses, which means it has exactly the force of a reminder:
   a witness can assert anything and the ledger accepts the string.

   Two gates, one seam, no judgment calls:
     :witness  a commit that claims a fix must cite a bead whose witness
               carries revert-to-red evidence -- a RED verdict, a revert or
               replay of it, and a number.
     :roster   every *_test.clj on disk must be named by the runner, no name
               may point at a missing file, no suite may be registered twice,
               and a name the runner runs must be one it requires. The
               duplicate-registration fault recurred on two consecutive beads
               (bd-978f at unit_runner.clj:3438 and bd-6473 at :3447, lint:
               duplicate require of bb-agent.eval-load-gate-test), so it is a
               live defect class and not a hypothetical.

   The seam is .githooks/pre-commit, wired by `git config core.hooksPath
   .githooks`. It runs `bb commit-gate`, which reads the message being
   committed and the tree, and exits 1 on VETO.

   Every gate below is pure over its inputs so both are unit-testable without
   a repository, a git binary, or a commit; only -main touches disk."
  (:require [bb-agent.pass-veto :as pv]
            [bb-agent.test-roster :as tr]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def runner-path "test/bb_agent/unit_runner.clj")
(def ledger-path ".beads/tasks.edn")

(def bead-id-re #"(?i)\b(bd-[0-9a-z]{4})\b")
(def bug-fix-re #"(?i)\b(fix|fixes|fixed|bug|bugfix|defect|regression|repair|broken|flake)\b")
(def red-re #"(?i)\b(red|failing|failures|errors)\b")
(def replay-re #"(?i)(revert|replay|stash|unfix|seed|without the fix|backstop|against the unfixed)")

(defn strings-in
  "Every string leaf of a nested EDN value, plus keyword names. A witness is
   searched wherever its receipts were filed, so a gate cannot be dodged by
   nesting the claim one level deeper."
  [x]
  (cond
    (string? x) [x]
    (keyword? x) [(name x)]
    (symbol? x) [(str x)]
    (map? x) (mapcat (fn [[k v]] (concat (strings-in k) (strings-in v))) x)
    (sequential? x) (mapcat strings-in x)
    (set? x) (mapcat strings-in (seq x))
    :else []))

(defn red-receipt?
  "True when a witness proves the RED step rather than asserting it: a red or
   failure verdict, a word showing it was a revert or replay of the unfixed
   code, and at least one number, because a count is what makes it an
   observation instead of an opinion."
  [witness]
  (if (some? witness)
    (let [ss (strings-in witness)]
      (and (boolean (some #(re-find red-re %) ss))
           (boolean (some #(re-find replay-re %) ss))
           (boolean (some #(re-find #"\d" %) ss))))
    false))

(defn- veto
  ([gate detail] (veto gate detail nil))
  ([gate detail evidence]
   {:gate gate :verdict :veto :detail detail :evidence (or evidence [])}))

(defn- pass [gate detail]
  {:gate gate :verdict :pass :detail detail})

(defn witness-gate
  "Gate 1. A commit whose message claims a fix must cite at least one bead id,
   and every cited bead must already carry revert-to-red witness evidence.
   `beads` is an id-to-bead map, so this stays pure and testable.

   A message that claims no fix is out of scope, not exempt: the gate is about
   witness evidence for fixes, and a gate that demanded revert-to-red receipts
   for a memo edit is a gate somebody would learn to bypass."
  ([message] (witness-gate message {}))
  ([message beads]
   (if-not (re-find bug-fix-re message)
     (pass :witness "message claims no fix; witness gate not applicable")
     (let [first-line (or (first (str/split-lines (str message))) "")
           ids (distinct (map second (re-seq bead-id-re (str message))))]
       (if (empty? ids)
         (veto :witness
               (str "bug-fix commit cites no bead id, so its witness lives nowhere: "
                    (pr-str first-line))
               [{:command "bb commit-gate --message <msg>" :file ".beads/tasks.edn"}])
         (let [unwitnessed (remove #(red-receipt? (:witness (get beads %))) ids)]
           (if (seq unwitnessed)
             (veto :witness
                   (str "bead(s) " (str/join ", " unwitnessed)
                        " lack revert-to-red witness evidence (a RED verdict, its"
                        " revert or replay, and a count)")
                   (mapv (fn [id]
                           {:file ledger-path
                            :bead id
                            :witness (or (:witness (get beads id)) :absent)
                            :command (str "bb beads show " id)})
                         unwitnessed))
             (pass :witness (str "revert-to-red evidence present on " (str/join ", " ids))))))))))

(defn- occurrences
  "[1-based-line, ns] for every match of `re` in `text`, line by line, so a
   duplicate can be reported with the two lines that caused it."
  [text re]
  (let [ls (str/split-lines (str text))]
    (mapcat (fn [i] (mapv (fn [m] [(inc i) (second m)]) (re-seq re (nth ls i))))
            (range (count ls)))))

(defn duplicate-registrations
  "Test suites named more than once in the runner text, as
   [{:ns, :lines, :kind}]. Both registration doors are counted: the :requires
   vector and the run-tests call, because a suite wired twice is a lint warning
   that hides a roster nobody can trust."
  [text]
  (let [req (occurrences text #"\[([a-z0-9][a-z0-9.\-]*-test)\]")
        run (occurrences text #"'([a-z0-9][a-z0-9.\-]*-test)\b")]
    (concat
      (for [[ns ls] (group-by second req)
            :when (> (count ls) 1)]
        {:ns ns :lines (vec (sort (map first ls))) :kind :requires})
      (for [[ns ls] (group-by second run)
            :when (> (count ls) 1)]
        {:ns ns :lines (vec (sort (map first ls))) :kind :run-tests}))))

(defn roster-gate
  "Gate 2 over an already-read roster and runner text. Pure: `roster` is the map
   from bb-agent.test-roster/roster, `runner-text` the runner file contents."
  [roster runner-text]
  (let [never (mapv (fn [row] (or (:rel row) (:ns row))) (:never-run roster))
        ghosts (vec (:ghost roster))
        unreq (vec (:run-but-not-required roster))
        dups (vec (when runner-text (duplicate-registrations runner-text)))
        ev (fn []
             (vec (concat
                    (mapv (fn [f] {:file f :command (str "bb test-roster " (:root roster))}) never)
                    (mapv (fn [n] {:file runner-path :bead n}) ghosts)
                    (mapv (fn [d] {:file runner-path :line (first (:lines d))
                                   :lines (:lines d) :note (:kind d)}) dups))))]
    (cond
      (seq never) (veto :roster
                        (str (count never) " test file(s) on disk that no runner names: "
                             (str/join ", " never))
                        (ev))
      (seq ghosts) (veto :roster
                         (str (count ghosts) " runner name(s) with no test file behind them: "
                              (str/join ", " ghosts))
                         (ev))
      (seq dups) (veto :roster
                       (str (count dups) " suite(s) registered twice in " runner-path ": "
                            (str/join ", " (mapv (fn [d]
                                                   (str (:ns d) " @ " (str/join "/" (:lines d))))
                                                 dups)))
                       (ev))
      (seq unreq) (veto :roster
                        (str (count unreq) " suite(s) run but never required: " (str/join ", " unreq))
                        (ev))
      :else (pass :roster "assigned set equals executed set, no duplicate registration"))))

(defn verdict
  "The whole gate block over explicit inputs: :message, :beads, :roster,
   :runner-text, :review. :review is an optional parsed PASS/VETO verdict from a
   fresh-context brief; a VETO, or a brief that could not be parsed, blocks the
   commit path. Returns {:verdict :PASS|:VETO :gates [...] :evidence [...]}."
  [{:keys [message beads roster runner-text review]}]
  (let [gates (cond-> [(witness-gate (str message) beads)]
                (some? roster) (conj (roster-gate roster runner-text))
                (some? review) (conj (pv/veto-gate review)))
        vetoes (filterv #(= :veto (:verdict %)) gates)]
    {:verdict (if (seq vetoes) :VETO :PASS)
     :gates gates
     :evidence (reduce into [] (map :evidence vetoes))}))

(defn report
  "Hook-readable rendering of a verdict map: one line per gate, plus the
   evidence a veto was based on. Deterministic, so tests can assert on it."
  [v]
  (str/join "\n"
            (cons (str "commit-gate: " (name (:verdict v)))
                  (mapcat (fn [g]
                            (cons (str "  [" (str/upper-case (name (:verdict g))) "] " (name (:gate g))
                                       " - " (:detail g))
                                  (when (= :veto (:verdict g))
                                    (mapv (fn [e] (str "      evidence: " (pr-str e)))
                                          (:evidence g)))))
                          (:gates v)))))

(defn beads-index
  "id-to-bead map from a parsed ledger, tolerant of a bare map, a {:beads m} or
   {:tasks m} wrapper, or a sequence of bead maps. A ledger this cannot read
   yields {} and the witness gate then fails closed, because an unreadable
   ledger is not the same as a bead with no witness."
  [form]
  (cond
    (map? form) (if-let [inner (or (:beads form) (:tasks form))]
                  (beads-index inner)
                  (into {} (keep (fn [[k v]] (when (or (string? k) (keyword? k))
                                               [(str k) v]))
                                 form)))
    (sequential? form) (into {} (keep (fn [b] (when (map? b) [(str (:id b)) b])) form))
    :else {}))

(defn read-ledger
  "Parse the bead ledger at `path`, or nil when it cannot be read."
  [path]
  (try (edn/read-string (slurp path))
       (catch Exception _e nil)))

(defn- arg
  ([args flag] (arg args flag nil))
  ([args flag default] (or (get args flag) default)))

(defn- arg-str
  "Coerce one argv element to text without calling the alias `str`, which in this
   namespace names clojure.string: `(mapv str xs)` handed back nils and the gate
   died on its first starts-with? instead of rendering a verdict."
  [x]
  (cond
    (string? x) x
    (nil? x) ""
    (keyword? x) (name x)
    (symbol? x) (name x)
    :else (pr-str x)))

(defn parse-args
  "Flag/value pairs from hook or CLI argv. Only the flags this gate needs.
   Index-walked over a materialised vector: a hook can hand us an absent
   --message-file argument, and a gate that throws has failed open."
  [argv]
  (let [xs (mapv arg-str (vec argv))
        n (count xs)]
    (loop [i (long 0) acc {}]
      (if (>= i n)
        acc
        (let [x (nth xs i)
              nxt (nth xs (inc i) nil)]
          (if-not (str/starts-with? x "--")
            (recur (inc i) acc)
            (if (and (some? nxt) (not (str/starts-with? nxt "--")))
              (recur (+ i 2) (assoc acc x nxt))
              (recur (inc i) (assoc acc x true)))))))))

(defn commit-message
  "The message to police: --message, else --message-file, else the
   .git/COMMIT_EDITMSG git leaves behind."
  [root opts]
  (cond
    (arg opts "--message") (str (arg opts "--message"))
    (arg opts "--message-file") (try (slurp (arg opts "--message-file"))
                                     (catch Exception _e ""))
    :else (try (slurp (str root "/.git/COMMIT_EDITMSG"))
               (catch Exception _e ""))))

(defn -main
  "Usage: bb commit-gate [--repo ROOT] [--message MSG | --message-file PATH]
                        [--review-file PATH]
  Exits 1 on VETO, 0 on PASS, 2 when the repository state cannot be read."
  [& argv]
  (let [opts (parse-args argv)
        root (str (or (arg opts "--repo") (System/getProperty "user.dir")))
        msg (if (arg opts "--skip-witness") "" (commit-message root opts))
        ledger (read-ledger (str root "/" ledger-path))
        roster (tr/roster root)
        runner-text (try (slurp (str root "/" runner-path)) (catch Exception _e nil))
        review (when-let [rf (arg opts "--review-file")]
                 (pv/parse-verdict (try (slurp (str rf)) (catch Exception _e ""))))
        v (verdict {:message msg
                    :beads (beads-index ledger)
                    :roster (when (= :read (:status roster)) roster)
                    :runner-text runner-text
                    :review review})]
    (println (report v))
    (cond
      (not= :read (:status roster)) (do (println "commit-gate: cannot read the roster at" root)
                                        (System/exit 2))
      (= :VETO (:verdict v)) (System/exit 1)
      :else (System/exit 0))))
