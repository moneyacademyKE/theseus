(ns bb-agent.session-writer-class-test
  "The unlocked-hot-session-writer CLASS, tree-wide.

   bd-15f6's scanner read only session.clj, and verified unlocked hot-session
   writers lived outside it: rewind-session! (session-ops.clj), compact-sessions!
   and import-session!'s overwrite path (session-search.clj). Those are locked
   now; this namespace closes the CLASS rather than the instances:

     1. the scanner reads EVERY src/bb_agent/*.clj and refuses a destructive
        hot-session writer that escapes with-session-path-lock /
        with-session-lock / atomic-mutate-session!, unless a RECORDED allowlist
        entry says why that write cannot destroy turn history;
     2. the allowlist is checked for staleness in the same breath, so it cannot
        rot into a blanket exemption;
     3. a race test proves rewind serialises against an in-flight append."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.session-ops :as session-ops]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private nl (String. (char-array [(char 10)])))

(def ^:private src-dir "src/bb_agent")

(def ^:private destructive-tokens
  "Anything able to clobber or relocate a file in place."
  ["write-private-file!" "fs/move" "fs/delete-if-exists" "fs/delete" "(spit "])

(def ^:private session-path-tokens
  "Text that makes a destructive form a HOT SESSION-FILE writer. Deliberately
   narrow — 'sessions' alone matched nREPL sidecar and chaos-probe scaffolding
   and turned the guard into noise rather than a gate — but wide enough to spell
   the path the way each writer spells it: the first draft missed teleport
   import, which names the directory `default-sessions-dir` and its target
   `sfile`, so the scan reported the tree clean while an unlocked overwrite
   shipped. A guard whose vocabulary misses a writer is worse than no guard: it
   is a green light with a signature on it.

   `state/session-metadata/` is deliberately NOT a token. Metadata has its own
   path, lifecycle and cache, and folding it in would make every metadata writer
   look like a turn destroyer. A form that writes BOTH matches on its hot-path
   token, which is exactly why import-session! is caught."
  ["state/sessions" "session-file" "sess-file" "sfile" "default-sessions-dir"
   "session-turns"])

(def ^:private protected-tokens
  ["with-session-path-lock" "with-session-lock" "atomic-mutate-session!"])

(defn- form-name
  [line]
  (let [t0 (str/triml line)
        t (cond (str/starts-with? t0 "(defn-") (str/triml (subs t0 6))
                (str/starts-with? t0 "(defn") (str/triml (subs t0 5))
                :else t0)
        sp (str/index-of t " ")]
    (if sp (subs t 0 sp) t)))

(defn- defn-forms
  "Every top-level defn/defn- in src as {:name :line :text}.

   Line-based on purpose, not a paren scanner: top-level forms in this repo start
   at column 0, so a defn runs until the next column-0 form. Counting parens over
   raw text is the trap this guard exists to dodge - a char literal or a
   docstring mentioning a paren skews the balance and the guard starts lying
   about files that are fine."
  [src]
  (let [lines (vec (str/split-lines (str src)))
        starts (keep-indexed (fn [i l] (when (str/starts-with? l "(") i)) lines)
        total (count lines)
        bounds (mapv (fn [a i] [a (if (< (inc i) (count starts)) (nth starts (inc i)) total)])
                     starts (range (count starts)))]
    (vec (keep (fn [pair]
                 (let [a (nth pair 0)
                       b (nth pair 1)
                       head (str (get lines a ""))]
                   (when (or (str/starts-with? head "(defn ")
                             (str/starts-with? head "(defn-"))
                     {:name (form-name head)
                      :line (inc a)
                      :text (str/join nl (subvec lines a b))})))
               bounds))))

(defn- code-text
  "A form's text with comments and string literals blanked — docstrings included.

   The guard must read CODE, not prose. rewind-session!'s docstring explains that
   it takes `journal/with-session-path-lock`, and the first version of `protected?`
   matched that sentence: reverting the real call left the form looking locked and
   the red-proof test reported NOTHING. A guard satisfied by its own documentation
   is a guard satisfied by a comment about the bug.

   A ONE-PASS state machine, not two regex passes. Two passes corrupt each other:
   stripping comments first eats from a `;` that lives INSIDE a string literal to
   end of line (which is the closing quote), and the string rule then swallows the
   code after it. That is exactly how compact-sessions!, heal-session-hygiene!,
   stale-ephemeral-session-files and v178-plus-probes vanished from the scan —
   four real writers went unseen and only the writer-count assertion noticed.

   No regex literals here either: the reader never has to count backslashes to
   know what this matches."
  [form]
  (let [s (str (:text form))
        n (count s)
        quote-c (char 34)
        bs-c (char 92)
        semi-c (char 59)
        nl-str (str (char 10))]
    (loop [i 0 out (StringBuilder.) in-str? false esc? false]
      (if (>= i n)
        (str out)
        (let [c (.charAt s i)]
          (cond
            in-str?
            (do (.append out (char 32))
                (cond
                  esc? (recur (inc i) out true false)
                  (= c bs-c) (recur (inc i) out true true)
                  (= c quote-c) (recur (inc i) out false false)
                  :else (recur (inc i) out true false)))

            (= c quote-c)
            (do (.append out (char 32)) (recur (inc i) out true false))

            (= c semi-c)
            (recur (or (str/index-of s nl-str i) n) out false false)

            :else
            (do (.append out c) (recur (inc i) out false false))))))))

(defn- session-history-writer?
  "A form that can destroy turn history: it relocates or clobbers a file AND it
   names a hot session path.

   The `(not ... \"session-metadata\")` clause this replaces was a bug, not a
   refinement. It was meant to spare metadata-only writers, but import-session!
   writes the metadata file and the hot .edn inside the SAME critical section,
   so mentioning metadata excused the one writer whose hot overwrite mattered —
   the guard reported a clean tree while an unlocked whole-file replace shipped.
   Naming metadata is now merely not evidence; naming the hot path is."
  [form]
  (let [t (code-text form)]
    (and (some (fn [tok] (str/includes? t tok)) destructive-tokens)
         (some (fn [tok] (str/includes? t tok)) session-path-tokens))))

(defn- protected?
  [form]
  (let [t (code-text form)]
    (boolean (some (fn [tok] (str/includes? t tok)) protected-tokens))))

(def ^:private allowlist
  "RECORDED decisions, one per locked-out writer that survived triage. Each :why
   names why that write cannot destroy a turn. An entry whose file or defn is
   gone FAILS this suite (see the staleness test) - an allowlist nobody prunes is
   how a guard becomes a rubber stamp."
  #{{:file "compression.clj" :defn "compress-session-turns!"
     :why "writes state/session-compaction/<id>.edn, a checkpoint; the hot .edn is never touched"}
    {:file "dream.clj" :defn "dream!"
     :why "reads recent session files; its only write is the dream watermark state file"}
    {:file "eval_promote.clj" :defn "promote-session-turn!"
     :why "reads a session and writes a redacted eval fixture to out-path"}
    ;; plan-fs-directives and heal! were allowlisted under the narrow token set
    ;; because they mention `session-file` in prose. They perform no hot write,
    ;; so a correctly-scoped scanner does not see them at all — an allowlist
    ;; entry for a non-writer is exactly the rot the staleness test exists to
    ;; catch, and it caught these three.
    ;; [] was also allowlisted (0-byte .cli-thread-*.lock prunes); lock files
    ;; are not turn history, so the hot-path tokens no longer match it.
    {:file "state_hygiene.clj" :defn "prune-stale-ephemeral-sessions!"
     :why "deletes aged cli-ephemeral-*.edn, name-gated and lock-probed; never a live session"}
    {:file "chaos_probes_v178.clj" :defn "v178-plus-probes"
     :why "chaos probe: every write lands inside a fresh create-temp-dir"}})

(defn- allow-key
  "The identity an allowlist entry and a scanned form share: {:file :defn}.

   Two bugs died here. First, entries carry `:defn` and scanned forms carry
   `:name`, so the lookup compared {:defn \"x\"} against {:defn nil}. Second —
   and this one survived the first fix — the allowlist is a set of THREE-key
   maps (:file :defn :why) while this projected TWO keys, and `contains?` on a
   set compares whole maps. No entry could ever match, so the allowlist was
   dead weight and every writer was reported loose. Projection on both sides is
   the fix: compare identities, never whole records."
  [m]
  {:file (:file m) :defn (or (:defn m) (:name m))})

(defn- allow-keys
  "The allowlist projected to identities, built once."
  [allow]
  (into #{} (mapv allow-key allow)))

(defn- scanned-files
  []
  (vec (sort (mapv (fn [f] (str (fs/file-name f))) (fs/glob src-dir "*.clj")))))

(defn- all-forms
  []
  (vec (mapcat (fn [f]
                 (let [nm (str (fs/file-name f))
                       text (String. (fs/read-all-bytes f) "UTF-8")]
                   (mapv (fn [form] (assoc form :file nm)) (defn-forms text))))
               (fs/glob src-dir "*.clj"))))

(defn- writer-violations
  "The class guard: every destructive hot-session writer in src/bb_agent that
   neither takes the shared lock nor appears in the recorded allowlist."
  [forms allow]
  (let [writers (filterv session-history-writer? forms)
        loose (filterv (fn [f] (not (protected? f))) writers)
        keys (allow-keys allow)
        unreported (filterv (fn [f] (not (contains? keys (allow-key f)))) loose)]
    (vec (sort-by (fn [v] [(str (nth v 0)) (str (nth v 1))])
                  (mapv (fn [f] [(str (:file f)) (str (:name f)) (:line f)]) unreported)))))

(deftest every-destructive-hot-session-writer-is-locked-or-recorded
  (testing "tree-wide scan of src/bb_agent, not just session.clj"
    (let [forms (all-forms)
          files (scanned-files)
          writers (filterv session-history-writer? forms)
          violations (writer-violations forms allowlist)
          names (into #{} (mapv (fn [f] [(str (:file f)) (str (:name f))]) writers))]
      (is (>= (count files) 50)
          (str "the scan read the whole tree; found " (count files) " .clj files"))
      (is (>= (count writers) 12)
          (str "expected at least a dozen session writers, found " (count writers)))
      (testing "the writers this bead locked are inside the scanned set"
        (is (contains? names ["session_ops.clj" "rewind-session!"]))
        (is (contains? names ["session_search.clj" "compact-sessions!"]))
        (is (contains? names ["session_search.clj" "import-session!"]))
        (is (contains? names ["session.clj" "reset!"]))
        (is (contains? names ["session.clj" "compact-session-file!"])))
      (is (= [] violations)
          (str "unlocked hot-session writers: " (pr-str violations))))))

(deftest the-allowlist-cannot-rot
  (testing "every recorded entry still names a real, still-unlocked writer"
    (let [forms (all-forms)
          live (into #{} (mapv allow-key forms))
          keys (allow-keys allowlist)
          loose (into #{} (mapv allow-key (filterv (fn [f] (not (protected? f)))
                                                   (filterv session-history-writer? forms))))]
      (is (= (count allowlist) (count keys))
          "allowlist identities are unique once projected")
      (doseq [e allowlist]
        (is (contains? live (allow-key e))
            (str "stale allowlist entry (form is gone): " (pr-str (allow-key e))))
        (is (contains? loose (allow-key e))
            (str "obsolete allowlist entry (form is now locked, delete it): " (pr-str (allow-key e)))))
      (is (= (count allowlist) (count (into #{} (mapv allow-key allowlist))))
          "no duplicate allowlist entries"))))

(deftest the-guard-goes-red-when-a-locked-writer-is-reverted
  (testing "reverting rewind-session!'s lock makes the tree-wide scan report it"
    (let [path "src/bb_agent/session_ops.clj"
          src (String. (fs/read-all-bytes (fs/file path)) "UTF-8")
          lines (vec (str/split-lines src))
          starts (keep-indexed (fn [i l] (when (str/starts-with? l "(") i)) lines)
          total (count lines)
          bounds (mapv (fn [a i] [a (if (< (inc i) (count starts)) (nth starts (inc i)) total)])
                       starts (range (count starts)))
          target (first (filterv (fn [pair] (= (form-name (str (get lines (nth pair 0) "")))
                                              "rewind-session!"))
                                 bounds))]
      (is (some? target) "rewind-session! is a top-level form in session_ops.clj")
      (let [a (nth target 0)
            b (nth target 1)
            block (str/join nl (subvec lines a b))
            ;; The unlocked shape rewind had before this bead: read + whole-file replace.
            unlocked (-> block
                         (str/replace "(journal/with-session-path-lock" "(do (fn [_f]")
                         (str/replace "(journal/evict-turns-cache-path! p)" "nil"))
            fixture (str/join nl (concat (subvec lines 0 a)
                                         (str/split-lines unlocked)
                                         (subvec lines b)))
            forms (mapv (fn [form] (assoc form :file "session_ops.clj")) (defn-forms fixture))
            reported (mapv (fn [v] [(nth v 0) (nth v 1)]) (writer-violations forms allowlist))]
        ;; The fixture is the WHOLE file with one block swapped, so it parses to
        ;; session_ops.clj's full defn count, not to a hand-made four. Asserting 4
        ;; was my arithmetic, not the code's: the point is that the reverted
        ;; writer is still recognised, which the two assertions below prove.
        (is (> (count forms) 10)
            (str "the reverted fixture still parses the whole file, got " (count forms) " defns"))
        (is (contains? (into #{} (mapv (fn [f] (str (:name f))) (filterv session-history-writer? forms)))
                       "rewind-session!")
            "the reverted fixture is still recognised as a session-history writer")
        (is (some (fn [pair] (= ["session_ops.clj" "rewind-session!"] pair)) reported)
            (str "the guard must report the reverted writer; it reported " (pr-str reported)))))))

;; --------------------------------------------------- rewind vs an in-flight append

(defn- mk-turn
  [i]
  {:user/input (str "u" i)
   :assistant/final (str "a" i)
   :turn/id (str "t" i)
   :turn/started-at-ms (+ 1000 (long i))})

(defn- read-turns-file
  [p]
  (when (fs/regular-file? p)
    (let [s (String. (fs/read-all-bytes (fs/file p)) "UTF-8")]
      (if (str/blank? s) [] (edn/read-string s)))))

(deftest rewind-serialises-against-an-in-flight-append
  (testing "an append holding the lock cannot rename itself back after the truncation"
    (let [home (str (fs/create-temp-dir {:prefix "theseus-rewind-race-"}))
          sid "rewind-race"
          hot (fs/path home "state" "sessions" (str sid ".edn"))
          orig-write @#'session/write-private-file!]
      (fs/create-dirs (fs/parent hot))
      (spit (str hot) (pr-str (mapv mk-turn (range 6))))
      (with-redefs [config/home (constantly (str home))
                    session/write-private-file!
                    (fn [p c]
                      (when (= (str p) (str hot)) (Thread/sleep 600))
                      (orig-write p c))]
        (let [appender (future (session/append-turn! sid (mk-turn 6)))]
          (Thread/sleep 120)
          (let [res (session-ops/rewind-session! sid 2)]
            @appender
            (let [turns (read-turns-file hot)
                  inputs (into #{} (keep :user/input turns))]
              (is (true? (:ok? res)) (str "rewind failed: " (pr-str res)))
              ;; Seven turns existed when rewind finally ran (six seeded plus the
              ;; append); rewind drops the newest two, u5 and u6. Five survive, the
              ;; last of them u4. The count is the discriminator: 7 means the append
              ;; renamed over the rewind (unlocked), 4 means rewind truncated a
              ;; six-turn snapshot it read before the append landed.
              (is (= 5 (count turns))
                  (str "rewind must queue behind the append and then drop the newest two;"
                       " got " (count turns) " turns " (pr-str inputs)))
              (is (contains? inputs "u4") "the rewind saw the append: u4 is the 5th of 7")
              (is (not (contains? inputs "u6")) "the appended turn was one of the newest two")
              (is (not (contains? inputs "u5")) "the newest two were dropped"))))))))