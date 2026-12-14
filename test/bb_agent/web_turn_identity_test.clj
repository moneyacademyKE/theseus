(ns bb-agent.web-turn-identity-test
  "The seam: a session id is an IDENTITY on the protocol wire and an ENCODING
  problem only at the filesystem. These tests pin both halves at once — the id
  must survive a turn round trip verbatim, and the path builder must still
  encode it — so a future 'fix' that makes the sanitiser lossless fails here
  instead of quietly reintroducing a path-traversal hole.

  Regression source: `submit-turn!` ran the caller's session id through
  `session/safe-session-id` before storing it, so an A2A client that sent
  contextId \"a2a-contract\" got \"a2a_a2a-contract\" echoed back — its own
  identifier, rewritten. `approval-bypass!` made the same mistake on the
  comparison side, so a typed 'approve' never matched a pending approval whose
  stored :session/id carried a colon. Same class, two sites: the sanitiser
  applied where identity lives instead of where a path lives."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string]
            [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.session-lane :as session-lane]
            [bb-agent.approval :as approval]
            [bb-agent.web-turn :as turn]))

(def ^:private colon-id "a2a:contract")

(defn- with-temp-home [f]
  (let [home (fs/create-temp-dir {:prefix "theseus-identity-"})]
    (fs/create-dirs (fs/path home "state"))
    (fs/create-dirs (fs/path home "state" "sessions"))
    (with-redefs [config/home (fn [] (str home))]
      (f home))))

(deftest a-turn-preserves-the-callers-session-id-verbatim
  (with-temp-home
    (fn [_]
      (turn/reset-lane!)
      ;; The lane's worker is irrelevant here — this is about what the queue
      ;; records, not what the job does. Stub it so no turn actually runs.
      (with-redefs [session-lane/submit! (fn [& _] nil)]
        (testing "a colon-bearing id is not rewritten into a filesystem-safe form"
          (let [job (turn/submit-turn! {:session colon-id :text "say pong"})]
            (is (= colon-id (:session/id job))
                "the caller's identifier must round-trip unchanged")))
        (testing "the absent-session default still applies"
          (is (= "web" (:session/id (turn/submit-turn! {:session "" :text "hi"})))))
        (testing "a plain id is unaffected"
          (is (= "deck-1" (:session/id (turn/submit-turn! {:session "deck-1" :text "hi"})))))))))

(deftest the-filesystem-boundary-still-encodes
  (testing "the encoding did not disappear, it moved to where a path is built"
    (is (= "a2a_contract" (session/safe-session-id colon-id)))
    (is (not (clojure.string/includes? (session/safe-session-id colon-id) ":"))
        "a raw colon in a filename would be legal on POSIX but hostile everywhere else"))
  (testing "the on-disk layout is unchanged: identity verbatim, filename encoded"
    (with-temp-home
      (fn [_]
        (is (= "a2a_contract.edn" (fs/file-name (session/session-file colon-id))))
        (is (= "a2a_contract.edn" (fs/file-name (session/metadata-file colon-id))))
        (testing "and a blank id can never collapse a path onto a dotfile"
          (is (= "default.edn" (fs/file-name (session/session-file ""))))
          (is (= "default.edn" (fs/file-name (session/session-file nil)))))))))

(deftest a-callers-context-id-round-trips-byte-for-byte
  (with-temp-home
    (fn [_]
      (turn/reset-lane!)
      (with-redefs [session-lane/submit! (fn [& _] nil)]
        (let [job (turn/submit-turn! {:session colon-id
                                      :context-id "contract-42"
                                      :text "say pong"})]
          (is (= "contract-42" (:context/id job))
              "the protocol handle is stored as given, not derived from the session")
          (testing "and job-view echoes it unchanged, next to the verbatim session id"
            (let [view (turn/job-view (:job/id job))]
              (is (= "contract-42" (:context/id view)))
              (is (= colon-id (:session/id view))))))))))

(deftest a-typed-approve-resolves-for-a-colon-bearing-session
  (with-temp-home
    (fn [_]
      (turn/reset-lane!)
      (testing "pending approvals store the raw id, so the comparison must use it too"
        (approval/create-pending! colon-id :web
                                  {:tool/name "shell" :tool/args {:cmd "echo hi"}})
        (let [result (turn/approval-bypass! colon-id "approve")]
          (is (some? result) "a typed approval reply must find its own pending request")
          (is (true? (:resolved result)))))
      (testing "and a record written before the split (encoded) still resolves"
        ;; Pending approvals already on disk from before this change carry the
        ;; filesystem-safe form. The comparison must cross that boundary, or
        ;; every pre-existing approval becomes permanently unanswerable.
        (approval/create-pending! (session/safe-session-id colon-id) :web
                                  {:tool/name "shell" :tool/args {:cmd "echo hi"}})
        (let [result (turn/approval-bypass! colon-id "approve")]
          (is (some? result) "a legacy encoded record must still match the raw id")
          (is (true? (:resolved result))))))))
