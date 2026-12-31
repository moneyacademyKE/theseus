(ns bb-agent.session-test
  (:require [bb-agent.config :as config]
            [bb-agent.session :as session]
            [babashka.fs :as fs]
            [clojure.java.io]
            [clojure.string]
            [clojure.test :refer [deftest is use-fixtures]])
  (:import (java.nio.file Files)))

(def ^:private ^:dynamic *tmp* nil)

(defn- tmp-home-fixture [f]
  (let [dir (str (Files/createTempDirectory "theseus-session-test"
                                            (into-array java.nio.file.attribute.FileAttribute [])))]
    (with-redefs [config/home (constantly dir)]
      (binding [*tmp* dir]
        (f)))))

(use-fixtures :each tmp-home-fixture)

(deftest append-turn-caps-fat-tool-results
  (let [fat (apply str (repeat 40000 "x"))
        turn {:session/id "s1"
              :assistant/final "done"
              :tool/results [{:name "shell" :status :ok :stdout fat :stderr "tiny"}]}]
    (session/append-turn! "s1" turn)
    (let [persisted (first (session/load-turns "s1"))
          stdout (-> persisted :tool/results first :stdout)]
      (is (<= (count stdout) 33000) "the fat field is capped at persistence")
      (is (clojure.string/includes? stdout "truncated") "the marker keeps the cut visible")
      (is (clojure.string/includes? stdout "7232") "the marker reports the dropped count")
      (is (= "tiny" (-> persisted :tool/results first :stderr)) "small fields pass through")
      (is (= "done" (:assistant/final persisted)) "non-result fields are untouched"))))

(deftest medium-results-pass-through-untouched
  ;; 20k chars used to be chopped at the old 8192 cap (the prime suspect in
  ;; the 2026-12-06 truncation report); the cap is now 32768, so a 20k
  ;; result must survive persistence byte-for-byte, no marker.
  (let [body (apply str (repeat 20000 "y"))
        turn {:session/id "s1b"
              :tool/results [{:name "read_file" :status :ok :stdout body}]}]
    (session/append-turn! "s1b" turn)
    (let [persisted (first (session/load-turns "s1b"))
          stdout (-> persisted :tool/results first :stdout)]
      (is (= 20000 (count stdout)) "a 20k result is no longer capped")
      (is (not (clojure.string/includes? stdout "truncated")) "no persistence marker on a 20k result"))))

(deftest append-turn-leaves-small-results-alone
  (let [turn {:session/id "s2"
              :tool/results [{:name "shell" :status :ok :stdout "hello"}]}]
    (session/append-turn! "s2" turn)
    (is (= "hello" (-> (session/load-turns "s2") first :tool/results first :stdout)))))

(deftest cap-handles-empty-and-missing-results
  (session/append-turn! "s3" {:session/id "s3" :assistant/final "no tools"})
  (is (= 1 (count (session/load-turns "s3"))) "a turn without results persists fine"))



;; ── msg 3168 / topic 2370: a raw Var in a tool result silently deleted a turn ──
;; A run_workflow result carried :result #'user/old-p. pr-str publishes that
;; verbatim, edn/read-string has no dispatch macro for `'`, the next load threw,
;; and quarantine-and-recover-locked! salvaged only the COMPLETE LEADING turns —
;; the turn that leaked the Var, and every turn after it, vanished from session
;; memory while the archive kept a corpse nobody could read.

(defn- corrupt-corpse-names []
  (filter #(re-find #"\.corrupt-" (str %))
          (or (seq (.list (clojure.java.io/file *tmp* "state" "sessions"))) [])))

(deftest var-in-tool-result-round-trips
  (session/append-turn! "var-turn"
                        {:session/id "var-turn"
                         :user/input "probe"
                         :assistant/final "done"
                         :tool/results [{:tool/name "run_workflow"
                                         :status :ok
                                         :result (var session/append-turn!)
                                         :fn-thing map?
                                         :atom-thing (atom {:a 1})
                                         :path-thing (java.io.File. "/tmp/x")}]})
  (let [turns (session/load-turns "var-turn")
        res (-> turns first :tool/results first)]
    (is (= 1 (count turns)) "the turn survives persistence instead of being quarantined")
    (is (empty? (corrupt-corpse-names)) "a Var in a tool result must never trigger quarantine")
    (is (string? (:result res)) "the Var degrades to printed text")
    (is (re-find #"#'" (str (:result res))) "the printed text still names the Var")
    (is (= "done" (:assistant/final (first turns))) "sibling fields are untouched")))

(deftest turns-after-a-var-bearing-result-are-never-dropped
  (session/append-turn! "var-order" {:user/input "t1"})
  (session/append-turn! "var-order" {:user/input "t2"
                                     :tool/results [{:result (var session/load-turns)}]})
  (session/append-turn! "var-order" {:user/input "t3"})
  (is (= ["t1" "t2" "t3"] (mapv :user/input (session/load-turns "var-order")))
      "one odd tool result cannot cost the session its later turns"))

(deftest non-edn-values-in-keys-and-nested-colls-are-sanitised
  (session/append-turn! "var-nested"
                        {:user/input "nest"
                         :tool/results [{:status :ok
                                         :workflow/inner-calls [{:tool/args {(var session/load-turns) :x
                                                                            :y (list (atom 1))}}]}]})
  (let [turns (session/load-turns "var-nested")
        item (-> turns first :tool/results first :workflow/inner-calls first :tool/args)]
    (is (= 1 (count turns)) "nested Vars and atoms round-trip")
    (is (empty? (corrupt-corpse-names)) "no quarantine from a nested non-EDN value")
    (is (string? (first (:y item))) "a nested atom degrades to printed text")))

(deftest legacy-var-quote-corpse-degrades-cleanly
  (let [p (session/session-file "var-corpse")]
    (fs/create-dirs (fs/parent p))
    (spit (str p)
          "[{:user/input \"a\"} {:user/input \"b\" :tool/results [{:result #'user/old-p}]} {:user/input \"c\"}]")
    (let [turns (session/load-turns "var-corpse")]
      (is (= ["a"] (mapv :user/input turns)) "complete leading turns are still salvaged")
      (is (= 1 (count (corrupt-corpse-names))) "the unreadable file is archived, not deleted")
      (session/append-turn! "var-corpse" {:user/input "d"})
      (is (= ["a" "d"] (mapv :user/input (session/load-turns "var-corpse")))
          "the session keeps working after the repair"))))

(deftest list-metadata-ignores-stray-and-corrupt-files
  (session/touch-metadata! "good-session" {:provider :fake :model "m"})
  (let [dir (session/metadata-dir)]
    (spit (str (clojure.java.io/file (str dir) ".DS_Store")) "binary junk")
    (spit (str (clojure.java.io/file (str dir) "broken.edn")) "{unterminated")
    (let [rows (session/list-metadata)]
      (is (= 1 (count rows)))
      (is (= "good-session" (:session/id (first rows)))))
    (is (nil? (session/load-metadata "broken")))))

;; ── msg 3170 / topic 2370: a re-appended turn doubled whole replies ─────────
(deftest re-appending-the-same-turn-start-is-a-no-op
  (let [turn {:session/id "dup-1" :turn/started-at-ms 111
              :user/input "same" :assistant/final "answer"
              :tool/requests [{:tool/name "shell"}]}]
    (session/append-turn! "dup-1" turn)
    (session/append-turn! "dup-1" turn)
    (let [turns (session/load-turns "dup-1")]
      (is (= 1 (count turns)) "the same :turn/started-at-ms never lands twice")
      (is (= [111] (mapv :turn/started-at-ms turns))))))

(deftest duplicate-start-keeps-the-richer-copy
  (session/append-turn! "dup-2" {:session/id "dup-2" :turn/started-at-ms 222
                                 :user/input "q" :assistant/final "a"})
  (session/append-turn! "dup-2" {:session/id "dup-2" :turn/started-at-ms 222
                                 :user/input "q" :assistant/final "a"
                                 :tool/requests [{:tool/name "shell"} {:tool/name "read_file"}]
                                 :tool/results [{:tool/name "shell" :status :ok}]})
  (is (= 1 (count (session/load-turns "dup-2"))) "one turn per start")
  (is (= 2 (count (:tool/requests (first (session/load-turns "dup-2")))))
      "the copy carrying :tool/requests wins over the lean one")
  (is (= 1 (count (:tool/results (first (session/load-turns "dup-2"))))))
  (session/append-turn! "dup-2" {:session/id "dup-2" :turn/started-at-ms 222
                                 :user/input "q" :assistant/final "a"})
  (is (= 2 (count (:tool/requests (first (session/load-turns "dup-2")))))
      "a later lean re-append never demotes the richer copy"))

(deftest edit-retry-with-a-new-start-still-appends
  (session/append-turn! "dup-3" {:session/id "dup-3" :turn/started-at-ms 333 :user/input "first"})
  (session/drop-last-turn! "dup-3")
  (session/append-turn! "dup-3" {:session/id "dup-3" :turn/started-at-ms 444 :user/input "second"})
  (is (= [444] (mapv :turn/started-at-ms (session/load-turns "dup-3")))
      "the edit-retry path (drop-last + new start) is untouched"))

(deftest turns-without-a-start-are-never-deduped
  (session/append-turn! "dup-4" {:session/id "dup-4" :source :command :user/input "/models"})
  (session/append-turn! "dup-4" {:session/id "dup-4" :source :command :user/input "/stop"})
  (is (= 2 (count (session/load-turns "dup-4")))
      "command turns carry no start and must all survive"))

(deftest dedupe-collapses-an-already-duplicated-file
  (let [p (session/session-file "dup-5")]
    (fs/create-dirs (fs/parent p))
    (spit (str p)
          (pr-str [{:turn/started-at-ms 10 :user/input "a"}
                   {:turn/started-at-ms 20 :user/input "b"}
                   {:turn/started-at-ms 10 :user/input "a" :tool/requests [{:tool/name "shell"}]
                    :assistant/final "full"}]))
    (session/dedupe-turns-by-start! "dup-5")
    (let [turns (session/load-turns "dup-5")]
      (is (= [10 20] (mapv :turn/started-at-ms turns)) "duplicate collapse, order kept")
      (is (= 1 (count (:tool/requests (first turns)))) "the richer copy survives in place"))))

