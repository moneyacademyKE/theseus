(ns bb-agent.tool-goal-test
  "launch_goal: the seam that lets ordinary prompts reach the supervised
   goal runner. Covers the LLM-facing definition, dispatch with the turn's
   chat context threaded to the bridge, blank-spec handling, and one full
   turn through the real run-turn! loop with a stubbed provider.

   Every test runs against a throwaway git repo passed as `:cwd`. That is not
   decoration: `beads/repo-root` falls back to `user.dir` when no cwd is
   supplied, so a cwd-less launch binds its bead into whatever checkout the
   suite happens to be running from. Before 2026-12-12 that meant ~100
   `build the thing` / `a file named x.txt containing hi` beads per suite run
   were being written into the real `.beads/tasks.edn`. The isolation is the
   assertion — see `goal-beads-land-in-the-session-repo-not-the-checkout`."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.goal-bridge :as goal-bridge]
            [bb-agent.provider :as provider]
            [bb-agent.tool :as tool]
            [bb-agent.tools :as tools]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private checkout-store
  "The real store a cwd-less launch would pollute. Named so the isolation test
   can prove it stayed byte-identical."
  (str (System/getProperty "user.dir") "/.beads/tasks.edn"))

(defn- with-temp-repo
  "A throwaway workspace that looks like a checkout (has a `.git` dir) so
   `bind-bead!` accepts it, and a temp `config/home` so nothing else leaks."
  [f]
  (let [repo (str (fs/create-temp-dir {:prefix "tool-goal-"}))]
    (try
      (fs/create-dir (fs/path repo ".git"))
      (with-redefs [config/home (fn [] repo)]
        (f repo))
      (finally
        (fs/delete-tree repo)))))

(defn- store-beads [repo]
  (let [store (str repo "/.beads/tasks.edn")]
    (if (fs/exists? store)
      (vals (:beads (edn/read-string (slurp store))))
      [])))

(deftest launch-goal-is-advertised-to-the-llm
  (let [names (set (map #(get-in % [:function :name]) tools/definitions))]
    (is (contains? names "launch_goal")
        "the provider must see the tool or it can never choose it")))

(deftest dispatch-threads-turn-context-to-the-bridge
  (with-temp-repo
   (fn [repo]
     (let [calls (atom [])]
       (with-redefs [goal-bridge/dispatch-spec!
                     (fn [spec chat-id thread-id]
                       (swap! calls conj [spec chat-id thread-id])
                       (str "🚀 Goal `" spec "` launched"))]
         (let [result (tool/handle-tool-request
                       {:tool/name "launch_goal"
                        :tool/args {"spec" "a file named x.txt containing hi"
                                    :cwd repo}
                        :approval/policy :auto-all}
                       {:telegram/send-context {:chat-id -1001 :thread-id 4721}})]
           (is (= :ok (:status result)))
           (is (true? (:executed? result)))
           (is (str/includes? (:outcome result) "launched"))
           (is (= [["a file named x.txt containing hi" -1001 4721]] @calls)
               "the turn's chat/thread ids must ride to the bridge so the
                watcher reports back to the requesting topic")))))))

(deftest blank-spec-is-an-error-not-a-crash
  (with-temp-repo
   (fn [repo]
     (let [result (tool/handle-tool-request
                   {:tool/name "launch_goal"
                    :tool/args {"spec" "   " :cwd repo}
                    :approval/policy :auto-all}
                   {})]
       (is (= :error (:status result)))
       (is (str/includes? (str (:error/message result)) "spec"))))))

(deftest full-turn-runs-the-tool-through-the-real-loop
  (with-temp-repo
   (fn [repo]
     (let [calls (atom [])
           rounds (atom 0)]
       (with-redefs [provider/complete
                     (fn [_provider _request]
                       ;; one tool round, then a final answer — a provider
                       ;; that repeats the identical call gets stopped by
                       ;; the loop guard, which is correct behavior
                       (if (= 1 (swap! rounds inc))
                         {:content nil
                          :tool/requests [{:tool/name "launch_goal"
                                           :approval/policy :auto-all
                                           :tool/args {"spec" "build the thing"
                                                       :cwd repo}}]}
                         {:content "Goal launched — the outcome lands in this topic."}))
                     goal-bridge/dispatch-spec!
                     (fn [spec _chat-id _thread-id]
                       (swap! calls conj spec)
                       (str "🚀 Goal `" spec "` launched"))]
         (let [turn (core/run-turn! {:provider :fake :model "m"
                                     :react-ack false
                                     :cwd repo
                                     :telegram/send-context {:chat-id -1001 :thread-id 4721}}
                                    "build the thing")]
           (is (str/includes? (:assistant/final turn) "launched")
               "the model must be able to relay the outcome to the chat")
           (is (= ["build the thing"] @calls)
               "the real dispatch must reach the bridge")))))))

(deftest goal-beads-land-in-the-session-repo-not-the-checkout
  ;; The regression this file exists to prevent: a launch whose cwd resolves
  ;; to the checkout writes its task bead into the real store. Assert both
  ;; halves — the bead lands in the session repo, and the checkout is untouched.
  (let [before (if (fs/exists? checkout-store) (slurp checkout-store) nil)]
    (with-temp-repo
     (fn [repo]
       (with-redefs [goal-bridge/dispatch-spec! (fn [& _] "stub")]
         (let [result (tool/handle-tool-request
                       {:tool/name "launch_goal"
                        :tool/args {"spec" "isolation probe" :cwd repo}
                        :approval/policy :auto-all}
                       {})]
           (is (= :ok (:status result)))
           (is (= ["isolation probe"] (map :title (store-beads repo)))
               "the bead must be bound in the workspace the turn is working in")
           (is (= before (if (fs/exists? checkout-store) (slurp checkout-store) nil))
               "a suite run must never mutate the checkout's task store")))))))
