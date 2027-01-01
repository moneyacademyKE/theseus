(ns bb-agent.repl-session-poison-test
  "Absence-gate for the poisoned-nREPL heal (bd-a5c1).

   The workspace server died with a reader/SCI resolution fault and captured
   every repl_eval for the rest of the poller's lifetime. The contract under
   test: a poisoned reply restarts the lane EXACTLY once and returns the retry's
   value, an always-poison replacement terminates instead of recurring, a
   `.nrepl-port` that merely exists must be probed before it is pinned, and a
   plain typo'd symbol is never poison."
  (:require [babashka.fs :as fs]
            [bb-agent.repl-session :as rs]
            [clojure.test :refer [deftest is testing]]))

(def poison-msg
  "Unable to resolve symbol: clojure.lang.PersistentArrayMap$Seq [at clojure/tools/reader/impl/inspect.clj:52:1]")

(defn poisoned []
  {:ok? false :mode :nrepl :error poison-msg :statuses #{"error" "done"}})

(defn healthy [v]
  {:ok? true :mode :nrepl :value v :statuses #{"done"}})

(defn fake-lane
  "Stub the whole lane around `body`: fixed port, sticky session, and counted
   restart side effects. Returns the eval result plus {:stops n :starts n}."
  [port replies reply-fn body]
  (let [rec (atom {:stops 0 :starts 0})]
    (with-redefs [rs/ensure-port! (fn [_ _] {:port port :managed? true})
                  rs/ensure-session-id! (fn [_ _ _] "sticky-sid")
                  rs/stop-server! (fn [_] (swap! rec update :stops inc) true)
                  rs/start-managed-server! (fn [_] (swap! rec update :starts inc)
                                             {:port (inc port) :managed? true})
                  rs/bencode-exchange! (fn [_ _ _] (swap! replies inc) (reply-fn @replies))]
      (let [res (body)]
        (merge res @rec)))))

(deftest poison-signature-is-narrow-and-precise
  (testing "the real fault poisons"
    (is (true? (rs/poisoned-result? (poisoned)))))
  (is (true? (rs/poisoned-result? {:ok? false :stderr "at clojure/tools/reader/impl/inspect.clj:52:1"})))
  (is (true? (rs/poisoned-result? {:ok? false :error "Unable to resolve symbol: java.util.HashMap"}))
      "a capitalised dot-qualified name is a JDK class any JVM has")
  (testing "a typo is NOT poison - restarting a healthy lane is a self-inflicted outage"
    (is (false? (rs/poisoned-result? {:ok? false :error "Unable to resolve symbol: foo"}))))
  (is (false? (rs/poisoned-result? {:ok? false :error "Unable to resolve symbol: my.ns/bar"})))
  (is (false? (rs/poisoned-result? {:ok? false :error "Execution error (FileNotFoundException)"})))
  (testing "healthy and absent replies are never poison"
    (is (false? (rs/poisoned-result? (healthy "3")))))
  (is (nil? (rs/poisoned-result? nil))))

(deftest probe-classifies-poisoned-dead-and-live-lanes
  (rs/reset-lane-cache!)
  (testing "a poisoned probe marks :poisoned and quarantines the port itself"
    (with-redefs [rs/bencode-exchange! (fn [_ _ _] (poisoned))]
      (is (= :poisoned (rs/probe-port! 65001)))
      (is (true? (rs/quarantined? 65001)))))
  (rs/reset-lane-cache!)
  (testing "a refused socket is dead"
    (with-redefs [rs/bencode-exchange! (fn [_ _ _] {:ok? false :connect-error? true :error "Connection refused"})]
      (is (= :dead (rs/probe-port! 65002)))))
  (testing "a read timeout is live - an eval in flight must not look like a dead server"
    (with-redefs [rs/bencode-exchange! (fn [_ _ _] {:ok? false :connect-error? true :error "java.net.SocketTimeoutException: Read timed out"})]
      (is (= :live (rs/probe-port! 65003)))))
  (testing "an unexplained failure stays live rather than thrashing the lane"
    (with-redefs [rs/bencode-exchange! (fn [_ _ _] (healthy "3"))]
      (is (= :live (rs/probe-port! 65004)))))
  (rs/reset-lane-cache!)
  (testing "the probe is paid once per port, not on every repl_eval"
    (let [calls (atom 0)]
      (with-redefs [rs/bencode-exchange! (fn [_ _ _] (swap! calls inc) (healthy "3"))]
        (rs/probe-port! 65005)
        (rs/probe-port! 65005)
        (is (= 1 @calls)))))
  (rs/reset-lane-cache!))

(deftest quarantined-port-is-never-pinned-as-a-lane
  (rs/reset-lane-cache!)
  (let [dir (str (fs/create-temp-dir {:prefix "rs-poison-"}))
        port 65010]
    (try
      (spit (str (fs/path dir ".nrepl-port")) (str port "\n"))
      (is (= port (:port (rs/ensure-port! dir {:auto-start? false}))) "an ordinary .nrepl-port is still honoured")
      (rs/quarantine-port! port)
      (is (nil? (rs/ensure-port! dir {:auto-start? false})) "a quarantined port is refused though .nrepl-port still names it")
      (is (true? (rs/quarantined? port)))
      (rs/reset-lane-cache!)
      (rs/quarantine-port! port 0)
      (is (false? (rs/quarantined? port)) "the quarantine expires on its own")
      (is (= port (:port (rs/ensure-port! dir {:auto-start? false}))))
      (finally
        (rs/reset-lane-cache!)
        (fs/delete-tree dir)))))

(deftest poisoned-eval-restarts-the-lane-exactly-once
  (rs/reset-lane-cache!)
  (let [replies (atom 0)
        res (fake-lane 65020 replies
                       (fn [n] (if (= 1 n) (poisoned) (healthy "3")))
                       (fn [] (rs/eval-in-session! {:code "(+ 1 2)" :cwd "." :session-id "s-1"})))]
    (is (true? (:ok? res)))
    (is (= "3" (:value res)) "the retry's value is what the caller sees")
    (is (true? (:repl/healed? res)))
    (is (= 65020 (:repl/poisoned-port res)))
    (is (true? (rs/quarantined? 65020)) "the poisoned lane never gets another eval")
    (is (= 1 (:stops res)) "exactly one stop-server!")
    (is (= 1 (:starts res)) "exactly one start-managed-server!")
    (is (= 2 @replies) "one poisoned eval plus one retry, no loop")
    (rs/reset-lane-cache!)))

(deftest an-always-poison-lane-terminates-instead-of-recurring
  (rs/reset-lane-cache!)
  (let [replies (atom 0)
        res (fake-lane 65030 replies (fn [_] (poisoned))
                       (fn [] (rs/eval-in-session! {:code "(+ 1 2)" :cwd "." :session-id "s-2"})))]
    (is (false? (:ok? res)) "a replacement server that is also broken reports the fault")
    (is (true? (:repl/heal-failed? res)))
    (is (nil? (:repl/healed? res)))
    (is (= 1 (:stops res)) "still only one restart: the :auto-start? false branch is terminal")
    (is (= 1 (:starts res)))
    (is (= 2 @replies) "exactly two evals: the original and the terminal retry")
    (rs/reset-lane-cache!)))
