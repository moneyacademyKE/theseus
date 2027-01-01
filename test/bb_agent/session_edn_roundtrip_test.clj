(ns bb-agent.session-edn-roundtrip-test
  ;; The session-payload EDN round-trip CLASS, not the one sighting.
  ;;
  ;; One value that pr-str renders but the next reader cannot parse made
  ;; publishable-payload refuse, and a refusal leaves the session wedged: the
  ;; turns after it never get their turn with the pen. The shape of the class is
  ;; a payload that depends on anything other than the data it carries. Four ways
  ;; it happened, each with a test below: a non-EDN leaf, a keyword whose printed
  ;; form is two reader forms, an ambient printer binding left behind in this
  ;; process by some other tool, and redaction applied to finished text.
  ;;
  ;; The elision case is the nasty one. Under print-length a ten-element vector
  ;; prints elided, and EDN PARSES that, so the round-trip guard is structurally
  ;; blind to losing half the data. Every test here therefore asserts element
  ;; COUNTS, never parseability alone.)
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; Built from pieces, not written as one literal: the fixture EXISTS to prove
;; redaction fires on a well-formed GitHub-shaped token, and a bare literal
;; here is indistinguishable from a leaked credential to every scanner between
;; this editor and the linter (clj-kondo :hardcoded-secret on the spot).
(def ^:private token (str "ghp_" (apply str (repeat 3 "abcdefghijkl"))))

(defn- tmp-home [tag]
  (str (fs/create-temp-dir {:prefix (str "theseus-roundtrip-" tag "-")})))

(defn- mk-turn [i extra]
  (merge {:user/input (str "u" i)
          :assistant/final (str "a" i)
          :turn/id (str "t" i)
          :turn/started-at-ms (+ 1000 (long i))}
         extra))

(defn- hot-path [home sid]
  (fs/path home "state" "sessions" (str sid ".edn")))

(defn- on-disk [home sid]
  (String. (fs/read-all-bytes (fs/file (hot-path home sid))) "UTF-8"))

(defn- read-back [home sid]
  (edn/read-string (on-disk home sid)))

(defn- seam
  "A private fn under test, or a loud failure if it was renamed away. Asserting
   against a nil seam would pass by asserting nothing."
  [sym]
  (if-let [v (ns-resolve 'bb-agent.session sym)]
    @v
    (throw (ex-info "private seam is gone from bb-agent.session" {:sym sym}))))

(deftest safe-pr-str-pins-every-printer-var-a-payload-depends-on
  (testing "a payload is a function of its data, not of the last binding in this process"
    (let [ten (vec (range 10))]
      (is (= "[0 1 2 3 4 5 6 7 8 9]"
             (binding [*print-length* 3] (session/safe-pr-str ten)))
          "an elided vector parses, so the guard cannot see the amputation")
      (is (= "{:a {:b {:c 1}}}"
             (binding [*print-level* 2] (session/safe-pr-str {:a {:b {:c 1}}})))
          "print-level renders a form the reader rejects outright")
      (is (not (str/includes? (binding [*print-meta* true]
                                (session/safe-pr-str (with-meta [1] {:x true}))) "^"))
          "metadata is not part of the data being persisted")
      (is (= "{:foo/a 1, :b 2}"
             (binding [*print-namespace-maps* true] (session/safe-pr-str {:foo/a 1 :b 2})))
          "namespace-map shorthand is not EDN")
      (is (= "[1 2 3]" (binding [*print-dup* true] (session/safe-pr-str [1 2 3])))
          "print-dup emits read-back forms")))
  (testing "the reader check refuses exactly the identities that print as something else"
    (let [token? (seam 'edn-token?)]
      (is (false? (token? (keyword "a b"))) "a spaced keyword prints as two forms")
      (is (false? (token? (keyword ""))) "the empty keyword prints as a bare colon")
      (is (false? (token? (keyword ":bad"))) "a leading-colon keyword prints as an alias")
      (is (false? (token? (symbol "true"))) "a symbol claiming a literal reads back as a boolean")
      (is (false? (token? (symbol "nil"))) "ditto for nil")
      (is (true? (token? (keyword "foo" "bar/baz"))) "a readable slash keyword stays a keyword")
      (is (true? (token? :plain)) "ordinary keywords are untouched"))))

(deftest ambient-printer-bindings-cannot-corrupt-a-saved-session
  (testing "twelve turns written under hostile bindings round-trip with counts intact"
    (let [home (tmp-home "bindings")
          sid "bound-session"
          turns (mapv (fn [i] (mk-turn i {:payload (vec (range 40))
                                          :nested {:deep {:deeper (vec (range 40))}}}))
                      (range 12))]
      (with-redefs [config/home (constantly home)]
        (binding [*print-length* 2
                  *print-level* 2
                  *print-meta* true
                  *print-namespace-maps* true]
          (session/save-turns! sid turns))
        (let [back (read-back home sid)]
          (is (= 12 (count back)) "no turn was lost to the refusal")
          (is (= 40 (count (:payload (first back))))
              "the element count is the discriminator: an elision still parses")
          (is (= 40 (count (get-in (first back) [:nested :deep :deeper]))))
          (is (= (mapv :turn/id turns) (mapv :turn/id back)))
          (is (= 12 (count (session/load-turns sid))) "reloading from disk agrees"))))))

(deftest unreadable-keywords-and-symbols-degrade-to-text
  (testing "a keyword is never silently rewritten into a different keyword"
    (let [home (tmp-home "keywords")
          sid "kw-session"
          slashy (keyword "foo" "bar/baz")
          turns [(mk-turn 1 {:space (keyword "a b")
                             :empty (keyword "")
                             :alias (keyword ":bad")
                             :slashes slashy
                             :true-sym (symbol "true")
                             :nil-sym (symbol "nil")
                             :keep :plain/ok})
                 (mk-turn 2 {:fine 1})]]
      (with-redefs [config/home (constantly home)]
        (session/save-turns! sid turns)
        (let [back (read-back home sid)
              got (first back)]
          (is (= 2 (count back)) "no turn was lost to the refusal")
          (is (string? (:space got)) "the two-form keyword degraded instead of parsing as two forms")
          (is (#{"a b" ":a b"} (:space got)) "its content survived")
          (is (string? (:empty got)) "the empty keyword degraded")
          (is (string? (:alias got)) "the alias-looking keyword degraded")
          (is (string? (:true-sym got)) "a symbol claiming a literal degraded to its name")
          (is (string? (:nil-sym got)) "a nil-claiming symbol degraded instead of vanishing")
          (is (= slashy (:slashes got)) "a readable slash keyword was NOT downgraded")
          (is (= :plain/ok (:keep got)) "an ordinary keyword is untouched"))))))

(deftest non-edn-leaves-never-wedge-the-writer
  (testing "every hostile leaf type degrades to text, and the turn carrying it survives"
    (let [home (tmp-home "leaves")
          sid "leaf-session"
          turns [(mk-turn 1 {:v (var session/safe-pr-str)
                             :p #"re\d+"
                             :f (fn [x] (inc x))
                             :at (atom {:a 1})
                             :st #{:a :b :c}
                             :sys-out System/out})
                 (mk-turn 2 {:nan Double/NaN :inf Double/POSITIVE_INFINITY})
                 (mk-turn 3 {:clean "plain"})]]
      (with-redefs [config/home (constantly home)]
        (let [res (session/save-turns! sid turns)]
          (is (= 3 (count res)) "the writer returned every turn")
          (let [back (read-back home sid)]
            (is (= 3 (count back))
                "one raw Var used to delete its turn and every turn written after it")
            (is (= "plain" (:clean (nth back 2))))
            (is (string? (:v (first back))) "a Var degraded to its printed name")
            (is (str/includes? (:v (first back)) "safe-pr-str"))
            (is (string? (:p (first back))) "a Pattern degraded with its quoting intact")
            (is (string? (:f (first back))) "an anonymous fn degraded")
            (is (string? (:at (first back))) "an atom degraded")
            (is (coll? (:st (first back))) "a set became a readable container")
            (is (= #{:a :b :c} (set (:st (first back))))
                "every set element survived the degrade")
            (is (string? (:sys-out (first back))) "an arbitrary Java object degraded to text")
            (is (= back (edn/read-string (session/safe-pr-str back)))
                "reloading the value re-serializes to identical data, so no
                 unreadable form survived outside a string literal")))))))

(deftest secrets-redact-under-the-fallback-path
  (testing "attempt two and three redact too, because redaction moved onto the leaf"
    (let [home (tmp-home "secrets")
          sid "secret-session"
          ;; The Var is what forces the fallback coercions. Before the fix the
          ;; second and third attempts skipped redact-secrets entirely and wrote
          ;; the credential out verbatim while reporting a clean save.
          turns [(mk-turn 1 {:tool/results [{:tool/name "shell"
                                             :status :ok
                                             :stdout (str "listing " token " done")
                                             :header token}]
                             :v (var session/safe-pr-str)})
                 (mk-turn 2 {:note (str "authorization: Bearer " token)})]]
      (with-redefs [config/home (constantly home)]
        (session/save-turns! sid turns)
        (let [text (on-disk home sid)
              back (read-back home sid)]
          (is (= 2 (count back)) "the payload still round-trips")
          (is (not (str/includes? text token)) "no copy of the credential is on disk")
          (is (str/includes? text "REDACTED") "the leaf was redacted, not silently dropped")
          (is (every? string? (mapv :header (mapcat :tool/results back)))
              "redaction ran before serialization, not as surgery on finished text")
          (is (str/includes? (:note (second back)) "REDACTED"))
          (is (= 2 (count (session/load-turns sid))) "the session is still loadable"))))))

(deftest redaction-cannot-damage-the-quoting-the-guard-must-parse
  (testing "redacting a leaf before printing keeps the payload parseable"
    (let [redact-leaves (seam 'redact-leaves)
          ;; A secret abutting a newline and the closing quote is the case that
          ;; broke EDN: the text-wide pass matched across the quote boundary.
          raw (str "key=" token "\nnext line")
          out (session/safe-pr-str (redact-leaves {:a raw :b 1}))]
      (is (= 2 (count (edn/read-string out))) "the redacted payload kept its two entries")
      (is (not (str/includes? out token)) "and it carries no secret")
      (is (str/includes? (:a (edn/read-string out)) "\n")
          "the newline is real data again, not an unescaped break in the literal"))))

(deftest refusal-names-the-offender-instead-of-a-boolean
  (testing "the guard reports the reader complaint per attempt"
    (let [fault (seam 'round-trip-fault)]
      (is (nil? (fault "[{:a 1}]" 1)) "a good payload yields no fault")
      (is (str/includes? (str (fault "[{:a 1}]" 3)) "expected")
          "a short read says how many turns came back")
      (is (str/includes? (str (fault "17" 1)) "not a sequence")
          "a non-sequential read says so in type terms")
      (is (string? (fault "[{:a #" 1)) "a reader error yields the reader message")
      (is (str/includes? (str (fault "##Bad{x}" 1)) "##Bad")
          "the message names the offending token rather than collapsing to a boolean"))))

(deftest refusal-ex-data-carries-the-diagnostics
  (testing "a payload nothing can rescue refuses with faults, samples, and the turn count"
    (let [pp (seam 'publishable-payload)]
      ;; Force all three attempts to fail by making the serializer emit a tagged
      ;; form. This is the honest way to exercise the refusal: attempt three is
      ;; EDN by construction, so no natural payload reaches it.
      (with-redefs [session/safe-pr-str (fn [_] "[{:a #object[boom]}")]
        (try
          (pp [(mk-turn 1 {:a 1}) (mk-turn 2 {:b 2})])
          (is false "the guard must refuse a payload no attempt can rescue")
          (catch Exception e
            (let [d (ex-data e)]
              (is (= "session payload cannot be made EDN-readable; refusing to overwrite"
                     (ex-message e)))
              (is (= 2 (:turns d)) "the refusal says how many turns were at stake")
              (is (= 3 (count (:edn/errors d))) "one fault per attempt, not one boolean")
              (is (every? string? (:edn/errors d)))
              (is (every? #(str/includes? % "tag object") (:edn/errors d))
                  "each fault names the tag the reader rejected")
              (is (= 3 (count (:payload-samples d))) "each attempt head is shown")
              (is (every? #(<= (count %) 200) (:payload-samples d))
                  "samples stay bounded so the refusal cannot bloat the log")))))
      (testing "a healthy payload never throws"
        (is (str/starts-with? (pp [(mk-turn 1 {:a 1})]) "["))))))

(deftest quarantine-salvage-is-not-elided-either
  (testing "the rescue path serializes through safe-pr-str, so the last copy stays complete"
    (let [home (tmp-home "quarantine")
          sid "sick-session"
          p (hot-path home sid)]
      (fs/create-dirs (fs/parent p))
      ;; A real unreadable file: one complete leading turn, then a torn tail.
      (spit (str p)
            (str (pr-str [(mk-turn 1 {:big (vec (range 40))})]) " {:broken \"cut"))
      (with-redefs [config/home (constantly home)]
        (let [recovered (binding [*out* *err* *print-length* 2]
                          (session/load-turns sid))]
          (is (= 1 (count recovered)) "the complete leading turn was salvaged")
          (is (= 40 (count (:big (first recovered))))
              "the rescue must not elide the data it is rescuing")
          (let [text (on-disk home sid)]
            (is (= 1 (count (edn/read-string text))) "the salvaged file is EDN-readable")
            (is (= 40 (count (:big (first (edn/read-string text)))))
                "and it kept the salvaged turn whole")
            (is (some #(str/includes? % ".corrupt-") (mapv str (fs/list-dir (fs/parent p))))
                "the unreadable original was archived, never deleted")))))))

(deftest sibling-writers-ride-the-same-serializer
  (testing "the archive jsonl, the metadata file, and compaction pin the printer too"
    (let [home (tmp-home "siblings")
          sid "sibling-session"
          turns (mapv (fn [i] (mk-turn i {:body (vec (range 40))})) (range 12))]
      (with-redefs [config/home (constantly home)]
        (binding [*print-length* 2 *print-level* 2 *print-namespace-maps* true]
          (session/save-turns! sid turns)
          (session/compact-session-file! sid {:keep-full 3})
          (session/save-metadata! sid {:session/id sid
                                       :cwd "/tmp/nowhere"
                                       :history (vec (range 40))
                                       :deep {:deeper (vec (range 40))}}))
        (let [arch (fs/path home "state" "sessions" "archive" (str sid ".edn.jsonl"))]
          (is (fs/exists? arch) "compaction archived the older turns")
          (let [lines (str/split-lines (slurp (str arch)))]
            (is (= 9 (count lines)) "one EDN value per archived turn")
            (is (every? (fn [l] (= 40 (count (:body (edn/read-string l))))) lines)
                "no archived turn was written as an elision")
            (is (not (some #(str/includes? % " ...") lines)))))
        (let [parsed (read-back home sid)]
          (is (= 12 (count parsed)) "compaction slims the hot file, it does not drop turns")
          (is (some :session/compacted? parsed) "the archived turns are marked slimmed"))
        (let [md (edn/read-string (slurp (str (fs/path home "state" "session-metadata"
                                                   (str sid ".edn")))))]
          (is (= 40 (count (:history md))) "metadata kept its full vector")
          (is (= 40 (count (get-in (session/load-metadata sid) [:deep :deeper])))))))))

(deftest size-probes-cannot-be-fooled-by-an-ambient-binding
  (testing "the persistence cap measures real size even when the printer is bound"
    (let [home (tmp-home "cap")
          sid "cap-session"
          big (vec (repeat 20000 {:key "value"}))]
      (with-redefs [config/home (constantly home)]
        (let [updated (binding [*print-length* 1]
                        (session/append-turn! sid
                                              (mk-turn 1 {:tool/results [{:tool/name "probe"
                                                                         :status :ok
                                                                         :data big}]})))
              back (read-back home sid)
              data (:data (first (:tool/results (first back))))]
          (is (= 1 (count updated)))
          (is (map? data)
              "a collection whose printed probe looked tiny under the binding must
               still have been bounded by the spill path")
          (is (:truncated? data) (str "the oversized collection was not capped: " (pr-str data)))
          (is (str/includes? (str (:preview data)) "truncated")))))))

(deftest trailing-bytes-after-the-first-form-are-not-a-healthy-session
  (testing "a torn tail past a complete leading vector still triggers quarantine-and-recover"
    (let [f (seam 'read-session-payload)]
      (is (= [{:a 1}] (f "[{:a 1}]")) "a clean payload reads")
      (is (= [{:a 1}] (f "[{:a 1}]  \n ")) "trailing whitespace is not trailing data")
      (is (thrown? Exception (f "[{:a 1}] {:b 2}"))
          "a second complete form is refused, not silently dropped")
      (is (thrown? Exception (f "[{:a 1}] {:broken \"cut"))
          "a torn tail is refused instead of parsing as the first form alone")))
  (testing "load-turns salvages the leading turns and archives the torn original"
    (let [home (tmp-home "torn-tail")
          sid "torn-session"
          p (hot-path home sid)]
      (fs/create-dirs (fs/parent p))
      (spit (str p) (str (pr-str [(mk-turn 1 {:k :v}) (mk-turn 2 {:k2 :v2})])
                         " {:broken \"cut"))
      (with-redefs [config/home (constantly home)]
        (binding [*out* *err*]
          (is (= 2 (count (session/load-turns sid)))
              "the two complete turns survived; before the fix the torn file read
               as a healthy 2-turn session and nothing was quarantined"))
        (is (= 2 (count (read-back home sid))) "the salvaged file is EDN-readable")
        (is (some #(str/includes? % ".corrupt-") (mapv str (fs/list-dir (fs/parent p))))
            "the torn original was archived as corrupt")))))


(deftest bare-pr-str-is-gone-from-the-serializer-seam
  (testing "absence gate: every payload writer in session.clj goes through safe-pr-str"
    (let [lines (str/split-lines (String. (fs/read-all-bytes (fs/file "src/bb_agent/session.clj")) "UTF-8"))
          raw-sites (keep-indexed (fn [i l] (when (str/includes? l "(pr-str ") (inc i))) lines)
          raw-bodies (keep-indexed (fn [_i l] (when (str/includes? l "(pr-str ") l)) lines)
          defn-lines (keep-indexed (fn [i l] (when (str/starts-with? l "(defn safe-pr-str") (inc i))) lines)]
      (is (= 1 (count defn-lines)) "safe-pr-str is one public top-level form")
      (is (= 1 (count raw-sites))
          (str "exactly one raw pr-str call may exist in this file; found lines " (pr-str raw-sites)))
      (is (= "(pr-str v)))" (str/trim (first raw-bodies))) "and it is safe-pr-str own body")
      (is (> (first raw-sites) (first defn-lines)) "it sits below the safe-pr-str header")
      (let [src (str/join "\n" lines)]
        (doseq [[site needle] {"attempt one" "safe-pr-str (redact-leaves updated)"
                               "attempt two" "safe-pr-str (mapv coerce-edn updated)"
                               "attempt three" "safe-pr-str (mapv text-only"
                               "salvage" "safe-pr-str (mapv coerce-edn recovered)"
                               "archive jsonl" "safe-pr-str item"
                               "metadata" "safe-pr-str metadata"
                               "size probe" "(count (safe-pr-str v))"}]
          (is (str/includes? src needle)
              (str site " does not serialize through safe-pr-str")))))))
