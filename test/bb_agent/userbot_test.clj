(ns bb-agent.userbot-test
  "ADR 0139: Embedded single-binary Telegram Userbot (grammers sidecar +
   bb-agent.userbot) — credential validation, secret redaction, 3-tier
   approval gating, mechanical FileChannel session lock, session import,
   and structured JSON sidecar dispatch."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.userbot :as ub]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io RandomAccessFile]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-ub-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest credential-validation-and-secret-redaction
  (let [valid-hash "0123456789abcdef0123456789abcdef"]
    (testing "valid creds pass shape validation"
      (let [res (ub/validate-creds {:api-id "1234567"
                                    :api-hash valid-hash
                                    :phone "+254712345678"})]
        (is (true? (:ok? res)))
        (is (= 1234567 (get-in res [:creds :api-id])))))

    (testing "malformed creds fail with specific field diagnostics"
      (let [bad (ub/validate-creds {:api-id "abc"
                                    :api-hash "short"
                                    :phone "0712345678"})]
        (is (false? (:ok? bad)))
        (is (= #{:api-id :api-hash :phone} (set (keys (:errors bad)))))))

    (testing "redact-secrets scrubs api_hash and 2FA password everywhere"
      (let [msg (str "auth failed for " valid-hash " with pass MySecret2FA!")
            cleaned (ub/redact-secrets msg {:api-hash valid-hash
                                            :password "MySecret2FA!"})]
        (is (not (str/includes? cleaned valid-hash)))
        (is (not (str/includes? cleaned "MySecret2FA!")))
        (is (str/includes? cleaned "[REDACTED]"))))))

(deftest three-tier-safety-and-approval-gating
  (is (= :read (ub/action-tier "whoami")))
  (is (= :read (ub/action-tier "dialogs")))
  (is (= :read (ub/action-tier "topics")))
  (is (= :read (ub/action-tier "history")))
  (is (= :read (ub/action-tier "search")))
  (is (= :read (ub/action-tier "download")))
  (is (= :mutate (ub/action-tier "upload")))
  (is (= :mutate (ub/action-tier "send")))
  (is (= :destructive (ub/action-tier "delete_channel")))
  (is (= :unknown (ub/action-tier "drop_tables")))

  (with-temp-home
   (fn [_dir]
     (testing "mutating actions fail closed without operator approval"
       (let [res (ub/run-userbot-tool {:action "send" :chat "123" :text "hi"} {})]
         (is (= :error (:status res)))
         (is (true? (:approval-required? res)))))

     (testing "destructive actions fail closed even with operator approval unless confirm_destructive is true"
       (let [res (ub/run-userbot-tool {:action "delete_channel" :chat "123"}
                                      {:userbot/operator-approved? true})]
         (is (= :error (:status res)))
         (is (true? (:destructive-confirm-required? res)))))

     (testing "unknown actions fail closed"
       (let [res (ub/run-userbot-tool {:action "nuke"} {})]
         (is (= :error (:status res))))))))

(deftest mechanical-session-lock-prevents-concurrent-mtproto-access
  (with-temp-home
   (fn [dir]
     (let [session-path (str (fs/path dir "state" "userbot" "session.sqlite"))
           lock-path (str session-path ".lock")]
       (fs/create-dirs (fs/parent lock-path))
       (with-open [raf (RandomAccessFile. lock-path "rw")
                   ch (.getChannel raf)]
         (let [held (.tryLock ch)]
           (is (some? held))
           (let [res (ub/with-session-lock session-path #(do {:ran true}))]
             (is (false? (:ok? res)))
             (is (true? (:lock-busy? res))))))
       ;; After release, lock succeeds cleanly
       (let [res (ub/with-session-lock session-path #(do {:ok? true :ran true}))]
         (is (true? (:ok? res)))
         (is (true? (:ran res))))))))

(deftest session-import-and-stub-json-sidecar-dispatch
  (with-temp-home
   (fn [dir]
     (let [src-session (str (fs/path dir "opencrabs.session"))
           stub-bin (str (fs/path dir "stub-userbot.sh"))
           bad-bin (str (fs/path dir "bad-userbot.sh"))]
       (spit src-session "SQLite format 3 stub")
       (let [imp1 (ub/import-session! src-session)
             imp2 (ub/import-session! src-session)]
         (is (true? (:ok? imp1)))
         (is (true? (:imported? imp1)))
         (is (fs/exists? (:path imp1)))
         (is (true? (:ok? imp2)))
         (is (false? (:imported? imp2)) "idempotent: does not overwrite existing session"))

       ;; Stub sidecar emitting valid JSON
       (spit stub-bin "#!/bin/sh\necho '{\"ok\":true,\"id\":42,\"username\":\"moe\"}'\n")
       (fs/set-posix-file-permissions stub-bin "rwxr-xr-x")
       (let [res (ub/run-userbot-tool {:action "whoami"} {:userbot/bin stub-bin})]
         (is (= :ok (:status res)))
         (is (= 42 (get-in res [:data :id])))
         (is (= "moe" (get-in res [:data :username]))))

       ;; Stub sidecar emitting malformed JSON fails cleanly without crashing
       (spit bad-bin "#!/bin/sh\necho 'not-json-at-all'\n")
       (fs/set-posix-file-permissions bad-bin "rwxr-xr-x")
       (let [res (ub/run-userbot-tool {:action "whoami"} {:userbot/bin bad-bin})]
         (is (= :error (:status res)))
         (is (str/includes? (str/lower-case (str (:error/message res))) "json")))))))
