(ns bb-agent.session-reset-lock-test
  "bd-15f6 - reset! must ride the same session lock bd-4efa closed for
   append-turn!/compact-session-file!, and the unlocked-writer CLASS must be
   mechanically impossible to reintroduce (ADR 0103).

   reset! deletes a compaction checkpoint and moves the hot session .edn aside,
   OUTSIDE the lock, while /new and /reset (telegram_intake.clj:703), the ACP
   delete (acp.clj:231) and workflow child cleanup (workflow.clj:243) call it. A
   writer already inside atomic-mutate-session! or compact-session-file!
   publishes with atomic temp-write + fsync + rename, so its rename lands AFTER
   the move: the reset is silently undone and pre-reset history is back on the
   hot path. A caller cannot tell a reset that stuck from one that was
   overwritten, which is what makes this a destroy bug and not a flake.

   With the fix reset! queues behind the lock holder, so the discriminating
   assertion is that the reset STUCK: the hot path is empty afterwards and no
   turn sits both there and inside the snapshot the reset moved aside.

   The second half is the guard bd-4efa admitted it did NOT build. It reads
   session.clj's own text, finds every defn that destructively touches session
   turn history, and demands the form take with-session-lock itself, delegate to
   atomic-mutate-session!, or be a helper whose only callers are protected. Its
   teeth are proven against a reverted copy held in memory, so the guard is
   shown red-when-reverted without touching disk."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def nl (str (char 10)))

;; ------------------------------------------------------------- race fixtures

(defn- tmp-home [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-reset-" prefix "-")})))

(defn- turn [i]
  {:user/input (str "u" i)
   :assistant/final (str "a" i)
   :turn/id (str "t" i)
   :turn/started-at-ms (+ 1000 (long i))})

(defn- read-turns-file [p]
  (when (fs/regular-file? p)
    (let [s (slurp (str p))]
      (if (str/blank? s) [] (edn/read-string s)))))

(defn- hot-raw [home sid]
  (read-turns-file (fs/path home "state" "sessions" (str sid ".edn"))))

(defn- moved-aside [home sid]
  (mapv read-turns-file (fs/glob (str home "/state/sessions")
                                 (str sid ".edn.archived-*"))))

(defn- archived-jsonl [home sid]
  (let [p (fs/path home "state" "sessions" "archive" (str sid ".edn.jsonl"))]
    (when (fs/regular-file? p)
      (->> (str/split-lines (slurp (str p)))
           (remove str/blank?)
           (mapv edn/read-string)))))

(defn- inputs [xs]
  (into #{} (keep :user/input) xs))

(defn- hot-after [home sid]
  (inputs (hot-raw home sid)))

(defn- snapshot [home sid]
  (inputs (mapcat identity (moved-aside home sid))))

(defn- survivors [home sid]
  (into (snapshot home sid) (hot-after home sid)))

(defn- resurrected
  "The fingerprint of a reset that was silently undone: a turn sitting BOTH on
   the live hot path and inside the snapshot the reset moved aside. Intersection,
   not union - a union is non-empty for any healthy reset and proves nothing."
  [home sid]
  (into #{} (filter (hot-after home sid)) (snapshot home sid)))

;; ------------------------------------------------------------- race behaviour

(deftest reset-during-append-does-not-resurrect-pre-reset-history
  (testing "an append holding the lock cannot rename itself back after the move"
    (let [home (tmp-home "append")
          sid "reset-append"
          orig-write @#'session/write-private-file!
          entered (promise)
          release (promise)]
      (with-redefs [config/home (constantly home)
                    session/write-private-file!
                    (fn [p c]
                      (when (and (str/ends-with? (str p) (str sid ".edn"))
                                 (str/includes? c "u90"))
                        (deliver entered true)
                        (deref release 700 :timeout))
                      (orig-write p c))]
        (try
          (session/save-turns! sid (mapv turn (range 3)))
          (let [a (future (session/append-turn! sid (turn 90)))]
            (is (true? (deref entered 5000 :no))
                "the append is paused inside its own locked publish")
            (session/reset! sid)
            (deliver release true)
            @a)
          (is (empty? (hot-after home sid))
              (str "the reset must stick; the hot path still holds "
                   (pr-str (hot-after home sid))))
          (is (empty? (resurrected home sid))
              (str "turns live in two places, so a reset was undone: "
                   (pr-str (resurrected home sid))))
          (is (= 1 (count (moved-aside home sid))) "exactly one reset snapshot")
          (is (= #{"u0" "u1" "u2" "u90"} (snapshot home sid))
              (str "the snapshot preserves everything that was live, got "
                   (pr-str (snapshot home sid))))
          (finally
            (deliver release true)
            (fs/delete-tree home)))))))

(deftest reset-during-compaction-does-not-rewrite-the-moved-aside-history
  (testing "compaction mid-flight cannot write pre-reset turns back to the hot path"
    (let [home (tmp-home "compact")
          sid "reset-compact"
          orig-slim @#'session/slim-old-turn
          entered (atom 0)
          expected (inputs (map turn (range 14)))]
      (with-redefs [config/home (constantly home)
                    session/slim-old-turn (fn [t]
                                            (when (zero? (swap! entered inc))
                                              (Thread/sleep 900))
                                            (orig-slim t))]
        (try
          (session/save-turns! sid (mapv turn (range 14)))
          (let [c (future (session/compact-session-file! sid {:keep-full 5}))]
            (Thread/sleep 150)
            (session/reset! sid)
            @c)
          (is (pos? @entered) "the slow compaction under test actually ran")
          (is (empty? (hot-after home sid))
              (str "compaction must not rename a slimmed history onto the hot path; hot holds "
                   (pr-str (hot-after home sid))))
          (is (empty? (resurrected home sid))
              (str "no turn may live twice: " (pr-str (resurrected home sid))))
          (is (= 1 (count (moved-aside home sid))) "exactly one reset snapshot")
          (is (= expected (survivors home sid))
              (str "all 14 turns preserved; got " (pr-str (survivors home sid))))
          (is (every? (survivors home sid) (inputs (archived-jsonl home sid)))
              "whatever reached the archive is accounted for, never orphaned")
          (finally
            (fs/delete-tree home)))))))

(deftest reset-clears-the-checkpoint-and-tolerates-a-missing-file
  (testing "the checkpoint is gone, and resetting an absent session is not an error"
    (let [home (tmp-home "ckpt")
          sid "reset-ckpt"
          ckpt (fs/path home "state" "session-compaction" (str sid ".edn"))]
      (with-redefs [config/home (constantly home)]
        (try
          (is (not (session/reset! sid)) "no file to move aside yields a falsy reset")
          (session/save-turns! sid (mapv turn (range 3)))
          (fs/create-dirs (fs/parent ckpt))
          (spit (str ckpt) "{:stale true}")
          (is (fs/regular-file? ckpt) "checkpoint seeded")
          (is (true? (session/reset! sid)) "a real reset reports true")
          (is (not (fs/exists? ckpt)) "the compaction checkpoint is cleared")
          (is (nil? (hot-raw home sid)) "the hot path is empty after the move")
          (is (= #{"u0" "u1" "u2"} (snapshot home sid)) "the snapshot holds the history")
          (finally
            (fs/delete-tree home)))))))

(deftest reset-serialised-against-two-writers-loses-nothing
  (testing "a reset landing between two concurrent appenders destroys no turn"
    (let [home (tmp-home "twowriters")
          sid "reset-two"
          orig-slim @#'session/slim-old-turn
          expected (inputs (concat (map turn (range 8))
                                   (map turn (range 100 105))
                                   (map turn (range 200 205))))]
      (with-redefs [config/home (constantly home)
                    session/slim-old-turn (fn [t]
                                            (Thread/sleep 15)
                                            (orig-slim t))]
        (try
          (session/save-turns! sid (mapv turn (range 8)))
          (let [w1 (future (dotimes [i 5] (session/append-turn! sid (turn (+ 100 i)))))
                w2 (future (dotimes [i 5] (session/append-turn! sid (turn (+ 200 i)))))]
            (Thread/sleep 40)
            (session/reset! sid)
            @w1
            @w2)
          (is (empty? (resurrected home sid))
              (str "a turn in two places means a reset was undone: "
                   (pr-str (resurrected home sid))))
          (is (= 1 (count (moved-aside home sid))) "one reset snapshot, not two")
          (is (= expected (survivors home sid))
              (str "lost " (pr-str (vec (remove (survivors home sid) expected)))))
          (is (empty? (fs/glob (str home "/state/sessions") "*.corrupt-*"))
              "serialisation must not quarantine a live session")
          (finally
            (fs/delete-tree home)))))))

;; ------------------------------------------------------------- the class guard

(def session-src-path "src/bb_agent/session.clj")

(def ^:private destructive-tokens
  "Anything able to clobber or relocate a session file."
  ["write-private-file!" "fs/move" "fs/delete-if-exists" "fs/delete" "(spit "])

(def ^:private metadata-exempt-token
  "Session METADATA is a separate path with its own lifecycle and its own cache;
   this directive is about turn history. Named so the exemption is a recorded
   decision rather than an oversight."
  "metadata-file")

(defn- form-name
  "The symbol defined by a column-0 defn line. Plain string arithmetic: a regex
   here would need a backslash-escaped paren, and this file already learned twice
   that escaping transport mangles backslashes."
  [line]
  (let [t (str/triml line)
        t (cond (str/starts-with? t "(defn-") (str/triml (subs t 6))
                (str/starts-with? t "(defn") (str/triml (subs t 5))
                :else (str/triml t))
        sp (str/index-of t " ")]
    (if sp (subs t 0 sp) t)))

(defn- defn-forms
  "Every top-level defn/defn- in src as {:name :text}, text verbatim.

   Line-based on purpose, not a paren scanner: top-level forms in this repo start
   at column 0, so a defn runs until the next column-0 defn. Counting parens over
   raw text is the exact trap this guard exists to dodge - a char literal such as
   the closing-paren one, or a docstring mentioning a paren, skews the balance
   and the guard starts lying about files that are fine."
  [src]
  (let [lines (vec (str/split-lines (str src)))
        starts (keep-indexed (fn [i l] (when (str/starts-with? l "(") i)) lines)
        bounds (map vector starts (concat (rest starts) [(count lines)]))]
    (->> (mapv (fn [[a b]]
                 (let [head (get lines a "")
                       text (str/join nl (subvec lines a b))]
                   {:defn? (or (str/starts-with? head "(defn ")
                               (str/starts-with? head "(defn-"))
                    :name (form-name head)
                    :text text}))
               bounds)
         (filterv :defn?))))

(defn- session-history-writer?
  "A defn that destructively touches session turn history."
  [{:keys [text]}]
  (and (not (str/includes? text metadata-exempt-token))
       (some #(str/includes? text %) destructive-tokens)))

(defn- direct-protected?
  "The form takes the lock itself, delegates to the locked mutation primitive, or
   declares itself lock-only by name."
  [{:keys [name text]}]
  (or (str/ends-with? (str name) "-locked!")
      (str/includes? text "with-session-lock")
      (str/includes? text "atomic-mutate-session!")))

(defn- callers-of [name forms]
  (filterv (fn [f] (str/includes? (:text f) (str "(" name))) forms))

(defn- exempt-via-callers
  "A writer is forgiven only when it has at least one caller and every caller is
   itself protected. A callerless writer is a violation, not vacuously safe:
   unreachable code is how the next bypass ships unnoticed."
  [name forms safe]
  (let [cs (callers-of name forms)]
    (and (seq cs) (every? #(safe (:name %)) cs))))

(defn- unlocked-writers
  "Names of session-history writers that escape with-session-lock, transitively
   to a fixpoint so a helper called only from locked code is not falsely accused."
  [forms]
  (let [names (mapv :name (filterv session-history-writer? forms))
        prot (into #{} (keep :name) (filterv direct-protected? forms))]
    (loop [safe prot pass 0]
      (let [loose (remove safe names)
            exc (into #{} (keep #(when (exempt-via-callers % forms safe) %)) loose)
            safe2 (into safe exc)]
        (if (or (= safe2 safe) (> pass 8))
          (vec (remove safe2 names))
          (recur safe2 (inc pass)))))))

(defn- unlock-form
  "Red fixture: rewrite ONE top-level form so it no longer takes the session lock,
   every other byte of the source untouched. A whole-file replace-first would have
   hit load-turns, which also calls with-session-lock, and the guard would then be
   accusing the wrong form - a fixture must differ from the fix the way the bug did."
  [src name]
  (let [lines (vec (str/split-lines (str src)))
        starts (keep-indexed (fn [i l] (when (str/starts-with? l "(") i)) lines)
        bounds (map vector starts (concat (rest starts) [(count lines)]))
        spans (remove nil?
                      (mapv (fn [[a e]] (when (= (form-name (get lines a "")) name) [a e]))
                            bounds))
        [a e] (first spans)
        block (str/join nl (subvec lines a e))
        unlocked (str/replace block "(with-session-lock session-id\n    (fn []" "(do")]
    (str/join nl (concat (subvec lines 0 a)
                         (str/split-lines unlocked)
                         (subvec lines e)))))

(defn- guard-violations [src]
  (unlocked-writers (defn-forms src)))

(deftest the-guard-sees-real-destruction-and-the-shipped-file-is-clean
  (testing "every session.clj writer is locked, and the scan really found them"
    (let [src (slurp (io/file session-src-path))
          forms (defn-forms src)
          writers (mapv :name (filterv session-history-writer? forms))
          violations (guard-violations src)]
      (is (pos? (count forms)) "top-level defn forms were parsed at all")
      (is (<= (count forms) 90) "the scan did not run away with nested forms")
      (is (>= (count writers) 4)
          (str "expected several session-history writers, found " (pr-str writers)))
      (is (some #{"reset!"} writers) "reset! is inside the scanned set")
      (is (some #{"compact-session-file!"} writers) "the locked primitives are scanned too")
      (is (not (some #{"save-metadata!"} writers)) "metadata is exempt by name, deliberately")
      (is (empty? violations)
          (str "session.clj writers bypass with-session-lock: " (pr-str violations))))))

(deftest reverting-the-reset-lock-turns-the-guard-red
  (testing "the class guard fails if reset! steps outside with-session-lock"
    (let [src (slurp (io/file session-src-path))
          reverted (unlock-form src "reset!")]
      (is (not= src reverted) "the revert fixture must actually mutate the source")
      (is (some #{"reset!"} (guard-violations reverted))
          (str "an unlocked reset! must be reported, got "
               (pr-str (guard-violations reverted))))
      (is (empty? (guard-violations src)) "and the shipped source is clean"))))

(deftest a-new-locked-out-writer-cannot-slip-past-the-guard
  (testing "an unlocked writer is refused, a locked one and a metadata one are not"
    (let [fixture (str/join nl
                            ["(ns x)"
                             "(defn wipe!"
                             "  [id]"
                             "  (fs/move (session-file id) elsewhere))"
                             "(defn keeper!"
                             "  [id]"
                             "  (with-session-lock id (fs/delete-if-exists (str id))))"
                             "(defn meta!"
                             "  [id]"
                             "  (write-private-file! (metadata-file id) payload))"])
          forms (defn-forms fixture)]
      (is (= 3 (count forms)) "the fixture parses to three defn forms")
      (is (= #{"wipe!" "keeper!"} (into #{} (mapv :name (filterv session-history-writer? forms))))
          "the metadata writer is exempt and the locked helper is a writer")
      (is (= ["wipe!"] (guard-violations fixture))
          (str "expected only wipe!, got " (pr-str (guard-violations fixture)))))))
