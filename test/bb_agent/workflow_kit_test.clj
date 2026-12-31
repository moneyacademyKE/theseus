(ns bb-agent.workflow-kit-test
  "Absence gate for the Code Mode read-range seam.

   read-range used to hand the read_file tool kebab-case :start-line /
   :end-line keys. The tool destructures snake_case, so every bounded
   read silently returned the WHOLE file — the exact bottleneck that
   flooded context and stranded turns."
  (:require [bb-agent.workflow-kit :as kit]
            [clojure.test :refer [deftest is]]))

(defn- capture-kit
  "Build the kit bindings with a recording call-tool-fn."
  []
  (let [seen (atom nil)]
    [(kit/build-kit-bindings {:cfg {:cwd "."}
                              :call-tool-fn (fn [tool-name tool-args]
                                              (reset! seen [tool-name tool-args])
                                              {:status :ok})
                              :parallel-fn (fn [xs f] (mapv f xs))
                              :inner-calls (atom [])
                              :check-delimiters-fn (fn [_] nil)})
     seen]))

(deftest read-range-hands-the-read-tool-snake-case-bounds
  (let [[kit seen] (capture-kit)
        read-range (get kit 'read-range)
        _ (read-range "src/bb_agent/workflow_kit.clj" 40 60)
        [tool-name tool-args] @seen]
    (is (= "read_file" tool-name))
    (is (= 40 (:start_line tool-args))
        "bounded read must pass snake_case :start_line")
    (is (= 60 (:end_line tool-args))
        "bounded read must pass snake_case :end_line")
    (is (nil? (:start-line tool-args))
        "kebab-case keys are ignored by read_file and return the whole file")))

(deftest read-range-coerces-bounds-to-longs
  (let [[kit seen] (capture-kit)
        read-range (get kit 'read-range)]
    (read-range "src/bb_agent/workflow_kit.clj" 1 80)
    (is (= 1 (:start_line (second @seen))))
    (is (= 80 (:end_line (second @seen))))))