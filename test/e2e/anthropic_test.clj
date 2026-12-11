(ns e2e.anthropic-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [org.httpkit.server :as server]))

(defn- run-agent [home prompt]
  (p/shell {:out :string
            :err :string
            :continue true
            :extra-env {"THESEUS_HOME" (str home)}}
           "bb" "agent" prompt))

(deftest anthropic-provider-persists-session-turn
  (let [home (fs/create-temp-dir {:prefix "theseus-anthropic-e2e-"})
        captured (promise)
        stop-server (server/run-server
                     (fn [req]
                       (deliver captured req)
                       {:status 200
                        :headers {"content-type" "application/json"}
                        :body (json/generate-string
                               {:content [{:type "text"
                                           :text "pong-anthropic"}]
                                :role "assistant"})})
                     {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop-server))
        config-file (fs/path home "config.edn")
        session-file (fs/path home "state" "sessions" "anthropic-session.edn")]
    (try
      (fs/create-dirs home)
      (spit (str config-file)
            (pr-str {:provider :anthropic-compatible
                     :model "claude-3-5-sonnet-20241022"
                     :session/id "anthropic-session"
                     :providers {:anthropic-compatible
                                 {:base-url (str "http://127.0.0.1:" port "/v1")
                                  :api-key "test-anthropic-key"}}}))
      (let [result (run-agent home "say pong")
            req (deref captured 1000 nil)]
        (is (= 0 (:exit result)) (:err result))
        (is (= "pong-anthropic" (clojure.string/trim (:out result))))
        (is (= :post (:request-method req)))
        (is (= "/v1/messages" (:uri req)))
        (is (= "test-anthropic-key" (get-in req [:headers "x-api-key"])))
        (is (= "2023-06-01" (get-in req [:headers "anthropic-version"])))
        (let [body (json/parse-string (slurp (:body req)) keyword)]
          (is (= "claude-3-5-sonnet-20241022" (:model body)))
          (is (= "say pong" (get-in body [:messages 0 :content]))))
        (let [turns (edn/read-string (slurp (str session-file)))
              turn (first turns)]
          (is (= 1 (count turns)))
          (is (= "anthropic-session" (:session/id turn)))
          (is (= :anthropic-compatible (:provider turn)))
          (is (= "claude-3-5-sonnet-20241022" (:model turn)))
          (is (= "pong-anthropic" (:assistant/final turn)))))
      (finally
        (stop-server)
        (fs/delete-tree home)))))

(deftest anthropic-provider-parses-tool-use
  (let [home (fs/create-temp-dir {:prefix "theseus-anthropic-tool-e2e-"})
        calls (atom 0)
        stop-server (server/run-server
                     (fn [_req]
                       (let [n (swap! calls inc)]
                         {:status 200
                          :headers {"content-type" "application/json"}
                          :body (json/generate-string
                                 (if (= 1 n)
                                   {:content [{:type "tool_use"
                                               :name "read_file"
                                               :input {:path (str (fs/path home "note.txt"))}}]
                                    :role "assistant"}
                                   {:content [{:type "text"
                                               :text "read complete"}]
                                    :role "assistant"}))}))
                     {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop-server))
        config-file (fs/path home "config.edn")
        session-file (fs/path home "state" "sessions" "anthropic-tool-session.edn")]
    (try
      (fs/create-dirs home)
      (spit (str (fs/path home "note.txt")) "hello from anthropic")
      (spit (str config-file)
            (pr-str {:provider :anthropic-compatible
                     :model "claude-3-5-sonnet-20241022"
                     :session/id "anthropic-tool-session"
                     :providers {:anthropic-compatible
                                 {:base-url (str "http://127.0.0.1:" port "/v1")
                                  :api-key "test-anthropic-key"}}}))
      (let [result (run-agent home "read note")
            turn (first (edn/read-string (slurp (str session-file))))]
        (is (= 0 (:exit result)) (:err result))
        ;; No approver in a plain run, so the refusal is sourced :no-approver
        ;; and the turn continues (aadeeb4, 2026-12-08). The pending-approval
        ;; sentence only appears when a human is attached to ask.
        (is (= ["read_file"] (mapv :tool/name (:tool/requests turn))))
        (is (= [:denied] (mapv :status (:tool/results turn))))
        (is (= [:no-approver] (mapv :denial/source (:tool/results turn))))
        (is (= false (get-in turn [:tool/results 0 :executed?])))
        (is (= 2 @calls) "the turn continues past the refusal, it does not dead-end"))
      (finally
        (stop-server)
        (fs/delete-tree home)))))

(deftest anthropic-provider-sends-system-tools-and-roundtrips-tool-results
  (let [home (fs/create-temp-dir {:prefix "theseus-anthropic-full-wire-"})
        reqs (atom [])
        stop-server (server/run-server
                     (fn [req]
                       (let [body (json/parse-string (slurp (:body req)) keyword)
                             n (count (swap! reqs conj body))]
                         {:status 200
                          :headers {"content-type" "application/json"}
                          :body (json/generate-string
                                 (if (= 1 n)
                                   {:content [{:type "tool_use"
                                               :id "toolu_xyz99"
                                               :name "read_file"
                                               :input {:path (str (fs/path home "note.txt"))}}]
                                    :role "assistant"}
                                   {:content [{:type "text"
                                               :text "note says: hello from anthropic"}]
                                    :role "assistant"}))}))
                     {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop-server))
        config-file (fs/path home "config.edn")]
    (try
      (fs/create-dirs (fs/path home "brain"))
      (spit (str (fs/path home "brain" "IDENTITY.md")) "SYSTEM-MARKER-99")
      (spit (str (fs/path home "note.txt")) "hello from anthropic")
      (spit (str config-file)
            (pr-str {:provider :anthropic-compatible
                     :model "claude-3-5-sonnet-20241022"
                     :session/id "anthropic-wire-session"
                     :approval/mode :auto-all
                     :providers {:anthropic-compatible
                                 {:base-url (str "http://127.0.0.1:" port "/v1")
                                  :api-key "test-anthropic-key"}}}))
      (let [result (run-agent home "read the note")]
        (is (= 0 (:exit result)) (:err result))
        (is (= "note says: hello from anthropic" (clojure.string/trim (:out result))))
        (is (= 2 (count @reqs)))
        (let [r1 (first @reqs)
              r2 (second @reqs)]
          (is (str/includes? (str (:system r1)) "SYSTEM-MARKER-99"))
          (is (not-any? #(= "system" (:role %)) (:messages r1)))
          (is (seq (:tools r1)))
          (is (every? #(and (string? (:name %)) (map? (:input_schema %))) (:tools r1)))
          (is (= "assistant" (get-in r2 [:messages 1 :role])))
          (is (= "toolu_xyz99" (get-in r2 [:messages 1 :content 0 :id])))
          (is (= "user" (get-in r2 [:messages 2 :role])))
          (is (= "tool_result" (get-in r2 [:messages 2 :content 0 :type])))
          (is (= "toolu_xyz99" (get-in r2 [:messages 2 :content 0 :tool_use_id])))))
      (finally
        (stop-server)
        (fs/delete-tree home)))))

