(ns bb-agent.compression-prune-test
  "Guards how much of an old tool argument survives pruning.

   Regression: `pruned-arg-cap` was 400 chars with an 80-char preview, so on a
   long-horizon task every earlier `write_file` body collapsed to an unreadable
   stub and the model could no longer see what it had actually written."
  (:require [babashka.fs]
            [bb-agent.compression :as compression]
            [bb-agent.config]
            [clojure.test :refer [deftest is testing]]))

(defn- pruned-old-arg
  "Prune with keep-recent 1 so the older round's arguments are in scope."
  [body]
  (let [msgs [{:role :assistant
               :tool/requests [{:tool/name "write_file"
                                :tool/args {:path "a.md" :content body}}]}
              {:role :tool :content "ok"}
              {:role :tool :content "ok"}]
        out (compression/prune-old-tool-results msgs 1)]
    (-> out first :tool/requests first :tool/args :content)))

(deftest moderate-old-arguments-survive-intact
  (testing "a 1500-char body sits below the cap and passes through verbatim"
    (let [body (apply str (repeat 1500 "x"))]
      (is (= body (pruned-old-arg body))))))

(deftest oversized-old-arguments-stay-bounded
  (testing "a 6000-char body is pruned and the breadcrumb reports the real size"
    ;; The pruned form carries the spill path, so its total length depends on
    ;; how long the data home happens to be. The suite now runs under a
    ;; disposable THESEUS_HOME (test-gate/run-isolated!), which made a fixed
    ;; `< 400` bound fail at 421 — a bound on PATH LENGTH, not on the payload.
    ;; The property that matters: the preview is capped, the breadcrumb names
    ;; the real size, and the result is a small fraction of the original.
    (let [body (apply str (repeat 6000 "y"))
          pruned (pruned-old-arg body)]
      (is (re-find #"arg pruned: 6000 chars" pruned))
      (is (< (count pruned) 1000)
          "bounded: the breadcrumb plus a short preview, not the whole body")
      (is (< (count pruned) (/ (count body) 5))
          "an order of magnitude smaller than the body it replaces"))))

(deftest async-hysteresis-compaction-zero-stall-zero-amnesia-and-overflow-guard
  (let [tmp (str (babashka.fs/create-temp-dir {:prefix "theseus-async-comp-"}))
        calls (atom 0)
        turns (vec (for [i (range 8)]
                     {:turn/index i
                      :user/input (str "User prompt " i " " (apply str (repeat 80 "x")))
                      :assistant/final (str "Assistant reply " i " " (apply str (repeat 80 "y")))}))]
    (try
      (with-redefs [bb-agent.config/home (constantly tmp)]
        ;; 1. Async within max-unsummarized-chars returns IMMEDIATELY with 0 sync LLM calls & all turns preserved
        (let [t0 (System/currentTimeMillis)
              msgs (bb-agent.compression/compress-session-turns!
                    "sess-async"
                    turns
                    {:tail-char-budget 400
                     :min-delta-turns 4
                     :async? true
                     :max-unsummarized-chars 50000
                     :call-llm-fn (fn [_]
                                    (Thread/sleep 120)
                                    (swap! calls inc)
                                    "SUMMARY: bg summary\nDECISIONS: keep fast")})
              dt (- (System/currentTimeMillis) t0)]
          (is (< dt 80) (str "async compaction must not block startup, took " dt "ms"))
          (is (= (* 2 (count turns)) (count msgs)) "zero turns dropped while background compaction runs")
          ;; Wait briefly for background checkpoint to land on disk
          (Thread/sleep 250)
          (is (= 1 @calls) "background compaction ran once asynchronously")
          (is (some? (bb-agent.compression/load-checkpoint "sess-async"))))
        ;; 2. Hard overflow (> max-unsummarized-chars) falls back to synchronous compaction
        (let [sync-calls (atom 0)
              msgs2 (bb-agent.compression/compress-session-turns!
                     "sess-overflow"
                     turns
                     {:tail-char-budget 400
                      :min-delta-turns 4
                      :async? true
                      :max-unsummarized-chars 100
                      :call-llm-fn (fn [_]
                                     (swap! sync-calls inc)
                                     "SUMMARY: emergency sync summary")})]
          (is (= 1 @sync-calls) "overflow guard compacts synchronously")
          (is (< (count msgs2) (* 2 (count turns))) "overflow history is actually compacted")))
      (finally
        (babashka.fs/delete-tree tmp)))))
