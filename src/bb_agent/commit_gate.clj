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
  (:require [babashka.process :as p]
            [bb-agent.pass-veto :as pv]
            [bb-agent.test-roster :as tr]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def runner-path "test/bb_agent/unit_runner.clj")
(def ledger-path ".beads/tasks.edn")

(def bead-id-re #"(?i)\b(bd-[0-9a-z]{4})\b")
(def bug-fix-re #"(?i)\b(fix|fixes|fixed|bug|bugfix|defect|regression|repair|broken|flake)\b")
(def red-re #"(?i)\b(red|failing|failures|errors)\b")
(def replay-re #"(?i)(revert|replay|stash|unfix|seed|removed|without the fix|backstop|against the unfixed)")
(def opt-out-re #"(?im)^\s*Commit-Gate-Opt-Out:\s*non-fix\s*$")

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

(defn- warn
  "A finding that must be seen and must not block. bd-ba8c bypassed the whole
   gate for an untracked test file another session dropped in the shared
   checkout: that class belongs in the report as a warning, not in the veto."
  [gate detail]
  {:gate gate :verdict :warn :detail detail :evidence []})

(defn- bead-witnesses
  "The evidence half of gate 1: a fix or source commit must cite a bead whose
   witness carries a RED verdict, its revert/replay, and a count."
  [message beads]
  (let [first-line (or (first (str/split-lines (str message))) "")
        ids (distinct (map second (re-seq bead-id-re (str message))))]
    (if (empty? ids)
      (veto :witness
            (str "src/ or bug-fix commit cites no bead id, so its witness lives nowhere: "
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
          (pass :witness (str "revert-to-red evidence present on " (str/join ", " ids))))))))

(defn witness-gate
  "Gate 1. Evidence, not title wording, puts a commit in scope: any staged path
   under src/, or a bug-fix claim in the message, demands a cited bead with
   revert-to-red witness evidence. A genuinely non-fix commit opts out explicitly
   with `Commit-Gate-Opt-Out: non-fix`; silence is never an opt-out.
   `beads` is an id-to-bead map and `src-files` the staged src/ paths, so this
   stays pure and testable."
  ([message] (witness-gate message {} nil))
  ([message beads] (witness-gate message beads nil))
  ([message beads src-files]
   (cond
     (re-find opt-out-re (str message))
     (pass :witness "explicit typed opt-out trailer: Commit-Gate-Opt-Out: non-fix")

     (or (re-find bug-fix-re (str message)) (seq src-files))
     (bead-witnesses message beads)

     :else
     (pass :witness "message claims no fix and no src/ paths staged; witness gate not applicable"))))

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
   from bb-agent.test-roster/roster, `runner-text` the runner file contents and
   `tracked` the test paths git knows about (see tracked-test-paths).

   The never-run veto is scoped to files this repo owns: tracked in HEAD or
   staged. An untracked suite is another session's work-in-progress sitting in a
   shared checkout, so it reports as a warning instead. Its author cannot
   register someone else's file, and a gate that blocks every commit in the tree
   until they do gets bypassed -- exactly what happened on 7bdba0a3 and 663c6b61.
   A TRACKED or STAGED unregistered suite still vetoes: the bd-978f / bd-6473
   class, a suite wired by nobody and invisible to every gate.

   nil `tracked` means git could not be read, so the veto stays unfiltered: a
   gate that cannot see fails closed rather than waving files through."
  ([roster runner-text] (roster-gate roster runner-text nil))
  ([roster runner-text tracked]
   (let [full (fn [rel] (if (str/starts-with? rel "test/") rel (str "test/" rel)))
         never-all (mapv (fn [row] (or (:rel row) (:ns row))) (:never-run roster))
         known? (fn [rel] (contains? tracked (full rel)))
         scoped (if (some? tracked) (filterv known? never-all) never-all)
         foreign (if (some? tracked) (remove known? never-all) [])
         warns (when (seq foreign)
                 [(warn :roster
                        (str (count foreign) " untracked test file(s) no runner names: "
                             (str/join ", " (mapv full foreign))
                             " -- foreign WIP in a shared checkout, reported not vetoed"))])
         ghosts (vec (:ghost roster))
         unreq (vec (:run-but-not-required roster))
         dups (vec (when runner-text (duplicate-registrations runner-text)))
         ev (fn []
              (vec (concat
                     (mapv (fn [f] {:file (full f) :command (str "bb test-roster " (:root roster))}) scoped)
                     (mapv (fn [n] {:file runner-path :bead n}) ghosts)
                     (mapv (fn [d] {:file runner-path :line (first (:lines d))
                                    :lines (:lines d) :note (:kind d)}) dups))))
         loud (fn [g]
                (cond-> g
                  (= :veto (:verdict g)) (assoc :evidence (ev))
                  (and (= :veto (:verdict g)) (seq warns)) (assoc :warns warns)))]
     (loud
       (cond
         (seq scoped) (veto :roster
                            (str (count scoped) " tracked/staged test file(s) on disk that no"
                                 " runner names: " (str/join ", " (mapv full scoped)))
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
                           (str (count unreq) " suite(s) run but never required: "
                                (str/join ", " unreq))
                           (ev))
         (seq warns) (first warns)
         :else (pass :roster "assigned set equals executed set, no duplicate registration"))))))

(defn verdict
  "The whole gate block over explicit inputs: :message, :beads, :roster,
   :runner-text, :src-files, :review, :tracked-tests. :review is an optional
   parsed PASS/VETO verdict from a fresh-context brief; a VETO, or a brief that
   could not be parsed, blocks the commit path. :skip-witness? is used by
   pre-commit, where no message exists yet and only the roster gate applies.

   Only :veto decides the verdict. :warn blocks ride along in :gates so the hook
   renders them, which is what makes an untracked foreign suite visible without
   making it somebody else's blocker."
  [{:keys [message beads roster runner-text src-files review skip-witness? tracked-tests]}]
  (let [gates (cond-> (when-not skip-witness?
                        [(witness-gate (str message) beads src-files)])
                (some? roster) (conj (roster-gate roster runner-text tracked-tests))
                (some? review) (conj (pv/veto-gate review)))
        gates (vec (concat (remove nil? gates) (mapcat :warns (remove nil? gates))))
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

(defn staged-src-files
  "Staged paths under src/ from `git diff --cached --name-only`. Returns nil
   when git cannot be read, so -main fails closed instead of letting a source
   commit slip through with empty evidence."
  [root]
  (let [res (try (p/shell {:dir (str root) :out :string :err :string}
                          "git" "diff" "--cached" "--name-only")
                 (catch Exception _e nil))]
    (when (and res (zero? (:exit res)))
      (->> (str/split-lines (str (:out res)))
           (filter #(str/starts-with? % "src/"))
           vec))))

(defn tracked-test-paths
  "Test paths git knows about: `git ls-files -- test` union the staged set.
   This is the evidence that scopes the never-run veto: an untracked file is a
   parallel session's work-in-progress, not a promise this commit made.
   Returns nil when git cannot be read so roster-gate falls back to its
   unfiltered veto -- an empty set is a real answer, an unreadable tree is not."
  [root]
  (let [ls (try (p/shell {:dir (str root) :out :string :err :string}
                         "git" "ls-files" "--" "test")
                (catch Exception _e nil))
        st (try (p/shell {:dir (str root) :out :string :err :string}
                         "git" "diff" "--cached" "--name-only")
                (catch Exception _e nil))]
    (when (and ls st (zero? (:exit ls)) (zero? (:exit st)))
      (into #{}
            (comp (map str/trim)
                  (remove str/blank?)
                  (filter #(str/ends-with? % "_test.clj")))
            (concat (str/split-lines (str (:out ls)))
                    (str/split-lines (str (:out st))))))))

(def hook-paths
  "The repo-owned commit hooks. git runs a hook only when it is executable, and
   only the INDEX mode decides that in every clone."
  [".githooks/pre-commit" ".githooks/commit-msg"])

(def executable-mode "100755")

(defn git-out
  "Run git in `root` and return {:exit :out :err}. Never throws: a failed git
   call is an answer its callers must fail closed on, not an exception."
  [root & args]
  (try
    (let [res (apply p/shell {:dir (str root) :out :string :err :string :continue true}
                     "git" args)]
      {:exit (:exit res) :out (str (:out res)) :err (str (:err res))})
    (catch Exception e
      {:exit -1 :out "" :err (or (ex-message e) "git failed")})))

(defn hook-index-modes
  "Map of hook path -> index mode, from `git ls-files -s`. Nil when git cannot
   be read: an unreadable index is not an answer, it is a missing fact."
  [root]
  (let [res (git-out root "ls-files" "-s" "--" ".githooks/pre-commit" ".githooks/commit-msg")]
    (when (zero? (:exit res))
      (into {}
            (keep (fn [line]
                    (let [[meta path] (str/split (str/trim line) #"\t")
                          parts (str/split (str/trim (or meta "")) #"\s+")]
                      (when (and path (>= (count parts) 2))
                        [path (first parts)]))))
            (str/split-lines (:out res))))))

(defn executable-hooks?
  "True when every repo-owned hook carries the executable bit in the git index."
  [root]
  (let [modes (hook-index-modes root)]
    (and (some? modes)
         (every? (fn [p] (= executable-mode (get modes p))) hook-paths))))

(defn repair-hook-modes!
  "Repair the index mode of every repo-owned hook with
   `git update-index --chmod=+x`, and return the modes after the repair. The
   working tree's exec bit is not what git runs: git reads the index mode, so
   chmod alone leaves the whole veto seam silently OFF in every clone (bd-36ae)."
  [root]
  (doseq [p hook-paths]
    (git-out root "update-index" "--chmod=+x" p))
  (hook-index-modes root))

(defn install-hooks!
  "Wire the repo-owned veto seam: core.hooksPath .githooks, the exec bit in the
   working tree, and the exec bit in the git INDEX. Idempotent in outcome, not
   just in config: a rewrite that drops the bit is repaired here."
  [root]
  (git-out root "config" "core.hooksPath" ".githooks")
  (doseq [p hook-paths]
    (try (p/shell {:dir (str root) :continue true} "chmod" "+x" p)
         (catch Exception _e nil)))
  (repair-hook-modes! root))


(defn -main
  "Usage: bb commit-gate [--repo ROOT] [--message MSG | --message-file PATH]
                         [--review-file PATH]
   Exits 1 on VETO, 0 on PASS, 2 when the repository state cannot be read."
  [& argv]
  (let [opts (parse-args argv)
        root (str (or (arg opts "--repo") (System/getProperty "user.dir")))
        skip? (boolean (arg opts "--skip-witness"))
        msg (if skip? "" (commit-message root opts))
        ledger (read-ledger (str root "/" ledger-path))
        src-files (staged-src-files root)
        tracked (tracked-test-paths root)
        roster (tr/roster root)
        runner-text (try (slurp (str root "/" runner-path)) (catch Exception _e nil))
        review (when-let [rf (arg opts "--review-file")]
                 (pv/parse-verdict (try (slurp (str rf)) (catch Exception _e ""))))
        v (verdict {:message msg
                    :beads (beads-index ledger)
                    :src-files src-files
                    :skip-witness? skip?
                    :roster (when (= :read (:status roster)) roster)
                    :runner-text runner-text
                    :tracked-tests tracked
                    :review review})]
    (cond
      (not= :read (:status roster)) (do (println "commit-gate: cannot read the roster at" root)
                                        (System/exit 2))
      (nil? src-files) (do (println "commit-gate: cannot read staged paths at" root)
                           (System/exit 2))
      (= :VETO (:verdict v)) (do (println (report v))
                                 (System/exit 1))
      :else (do (println (report v))
                (System/exit 0)))))
