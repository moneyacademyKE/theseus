(ns bb-agent.codemode-v2-test
  "ADR 0140: Native Babashka Code Mode v2 — auto-generated `t/*` SCI SDK,
   `t/list`, `t/search`, `t/help`, `t/ok!`, `call-tool!`, schema compression
   (`:codemode` / `:hybrid`), and `/codemode` slash command."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.tools :as tools]
            [bb-agent.workflow :as wf]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-cm-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest auto-generated-t-namespace-sdk-and-introspection-in-sci
  (let [calls (atom [])
        stub-call (fn [tname targs]
                    (swap! calls conj [tname targs])
                    (case tname
                      "read_file" {:status :ok :output (str "body:" (:path targs))}
                      "search" {:status :ok :output "hit-1\nhit-2"}
                      "shell" {:status :error :error/message "boom"}
                      {:status :ok :output "ok"}))]
    (testing "t/<kebab-name> routes through call-tool with zero drift + t/list, t/search, t/help, t/ok!"
      (let [res (wf/run-workflow!
                 {:script "(let [all (t/list)
                                 hits (t/search \"userbot\")
                                 doc (t/help \"read_file\")
                                 body (t/ok! (t/read-file {:path \"bb.edn\"}))
                                 s (call-tool! \"search\" {:pattern \"foo\"})]
                             {:count (count all)
                              :has-userbot (boolean (some #(= \"tg_userbot\" (:name %)) hits))
                              :doc-name (:name doc)
                              :body body
                              :s s})"}
                 {:workflow/call-tool stub-call})]
        (is (= :ok (:status res)) (pr-str res))
        (is (>= (get-in res [:result :count]) 25))
        (is (true? (get-in res [:result :has-userbot])))
        (is (= "read_file" (get-in res [:result :doc-name])))
        (is (= "body:bb.edn" (get-in res [:result :body])))
        (is (= "hit-1\nhit-2" (get-in res [:result :s])))
        (is (= [["read_file" {:path "bb.edn"}]
                ["search" {:pattern "foo"}]]
               @calls))))

    (testing "t/ok! throws structured error when tool fails"
      (let [res (wf/run-workflow!
                 {:script "(t/ok! (t/shell {:command \"false\"}))"}
                 {:workflow/call-tool stub-call})]
        (is (= :error (:status res)))
        (is (str/includes? (str (:error/message res)) "boom"))))))

(deftest schema-compression-for-codemode-and-hybrid
  (let [classic (tools/active-definitions {})
        hybrid (tools/active-definitions {:tools/mode :hybrid})
        codemode (tools/active-definitions {:tools/mode :codemode})
        classic-chars (count (json/generate-string classic))
        hybrid-chars (count (json/generate-string hybrid))
        codemode-chars (count (json/generate-string codemode))
        cm-names (set (map #(get-in % [:function :name]) codemode))
        hy-names (set (map #(get-in % [:function :name]) hybrid))]
    (is (= #{"discover_tools" "plan" "run_workflow"} cm-names)
        "pure codemode exposes only discover_tools, plan, and run_workflow")
    (is (contains? hy-names "read_file"))
    (is (contains? hy-names "run_workflow"))
    (is (contains? hy-names "discover_tools"))
    (is (< codemode-chars (* 0.15 classic-chars))
        (str "codemode must cut >85% of schema chars: " codemode-chars " vs " classic-chars))
    (is (< hybrid-chars (* 0.30 classic-chars))
        (str "hybrid must cut >70% of schema chars: " hybrid-chars " vs " classic-chars))
    (is (string? (tools/codemode-prompt-block {:tools/mode :codemode})))
    (is (nil? (tools/codemode-prompt-block {})))))

(deftest codemode-slash-command-toggles-and-persists-config
  (with-temp-home
   (fn [_dir]
     (config/write-config! {:provider :fake :model "m"})
     (is (= :codemode (intake/chat-command "/codemode")))
     (is (= :codemode (intake/chat-command "/codemode on")))
     (is (= :codemode (intake/chat-command "/codemode hybrid")))
     (is (= :codemode (intake/chat-command "/codemode off")))
     (let [r-on (intake/handle-chat-command :codemode "s1" "/codemode on" nil nil)]
       (is (= :codemode (:tools/mode (config/load-config))))
       (is (str/includes? (str/lower-case r-on) "codemode")))
     (let [r-hy (intake/handle-chat-command :codemode "s1" "/codemode hybrid" nil nil)]
       (is (= :hybrid (:tools/mode (config/load-config))))
       (is (str/includes? (str/lower-case r-hy) "hybrid")))
     (let [r-off (intake/handle-chat-command :codemode "s1" "/codemode off" nil nil)]
       (is (= :classic (:tools/mode (config/load-config))))
       (is (str/includes? (str/lower-case r-off) "classic"))))))
