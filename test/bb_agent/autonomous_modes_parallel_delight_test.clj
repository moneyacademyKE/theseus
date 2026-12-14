(ns bb-agent.autonomous-modes-parallel-delight-test
  "ADR 0147: Red/Green TDD for:
   - Parallel delight executor (runs off caller thread, never blocks session)
   - Telegram-native GIF/sticker delight (no image_gen in delight chips)
   - Flow Card keyboard has only Stop (CodeMode & Escalation are autonomous)
   - Autonomous Hybrid CodeMode promotion after N tool rounds in core/run-turn!
   - Autonomous Escalation on consecutive tool errors in core/run-turn!"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.tool-efficiency :as eff]
            [clojure.test :refer [deftest is]]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-auto-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest delight-runs-in-parallel-and-uses-telegram-gifs-without-mode-buttons
  (let [caller-tid (.getId (Thread/currentThread))
        worker-tid (promise)
        _ (delight/run-parallel! #(deliver worker-tid (.getId (Thread/currentThread))))
        wt (deref worker-tid 2000 :timeout)
        kb (delight/steering-keyboard "s-1")
        btns (first (:inline_keyboard kb))
        chips (delight/next-move-chips {:tool/results [] :assistant/final "hi"})]
    (is (number? wt))
    (is (not= caller-tid wt) "delight must execute on dedicated parallel thread")
    (is (= 1 (count btns)) "1-tap highest-utility Next Action button on Flow Card")
    (is (= "chip:auto_next" (:callback_data (first btns))))
    (is (string? (delight/chip-prompt "auto_next" "s-1")))
    (is (not (some #(= "gen_visual" (:action %)) chips))
        "delight chips must use native Telegram GIFs, not image_gen")
    (is (map? (get delight/default-mood-gifs :shipped)))))

(deftest core-autonomously-promotes-classic-to-hybrid-codemode
  (with-temp-home
   (fn [dir]
     (let [round (atom 0)
           tool-counts (atom [])
           events (atom [])]
       (spit (str (fs/path dir "a.txt")) "hello\n")
       (with-redefs [provider/complete
                     (fn [_prov req]
                       (swap! tool-counts conj (count (:provider/tools req)))
                       (let [r (swap! round inc)]
                         (if (<= r 3)
                           {:content ""
                            :tool/requests [{:tool/id (str "c" r)
                                             :tool/name "list_files"
                                             :tool/args {:path dir :depth r}}]
                            :usage {:input 10 :output 5}}
                           {:content "All done." :usage {:input 10 :output 5}})))]
         (let [turn (core/run-turn!
                     {:provider :fake
                      :model "m"
                      :cwd dir
                      :react-ack false
                      :tools/mode :classic
                      :tools/auto-hybrid-after-rounds 2
                      :approval/mode :auto-all
                      :status/emit #(swap! events conj %)}
                     "inspect files")]
           (is (true? (:turn/auto-hybrid? turn)))
           (is (some #(and (= :codemode/auto-promoted (:status %))
                           (= :codemode (:to %))) @events))
           (is (= 3 (last @tool-counts))
               "tool schema count must drop to pure :codemode (3 tools) hiding raw shell")))))))

(deftest shell-streak-nudger-fires-at-2-for-single-cmd-and-spares-batch
  (eff/reset-session! "s-sh2")
  (is (nil? (eff/record-and-advise! "s-sh2" "shell" {:cmd "echo 1"} {:status :ok})))
  (is (string? (eff/record-and-advise! "s-sh2" "shell" {:cmd "echo 2"} {:status :ok})))
  (is (nil? (eff/record-and-advise! "s-sh2" "shell" {:commands ["echo 3" "echo 4"]} {:status :ok}))))

(deftest core-autonomously-escalates-on-consecutive-tool-errors
  (with-temp-home
   (fn [dir]
     (let [round (atom 0)
           events (atom [])
           seen-models (atom [])]
       (with-redefs [provider/complete
                     (fn [_prov req]
                       (swap! seen-models conj (:model req))
                       (let [r (swap! round inc)]
                         (if (<= r 2)
                           {:content ""
                            :tool/requests [{:tool/id (str "e" r)
                                             :tool/name "read_file"
                                             :tool/args {:path (str (fs/path dir (str "missing-" r ".txt")))}}]
                            :usage {:input 10 :output 5}}
                           {:content "Recovered cleanly." :usage {:input 10 :output 5}})))]
         (let [turn (core/run-turn!
                     {:provider :fake
                      :model "fast-m"
                      :escalation/model "strong-m"
                      :cwd dir
                      :react-ack false
                      :approval/mode :auto-all
                      :status/emit #(swap! events conj %)}
                     "read missing files")]
           (is (true? (:turn/auto-escalated? turn)))
           (is (some #(= :infered/escalate (:status %)) @events))
           (is (some #(= "strong-m" %) @seen-models)
               "autonomous escalation must switch to :escalation/model")))))))
