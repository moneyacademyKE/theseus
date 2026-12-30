(require '[clojure.edn :as edn] '[clojure.java.io :as io])
(let [fs (vec (filter #(and (str/ends-with? (str %) ".edn")
                            (not (str/starts-with? (.getName (io/file %)) ".")))
                      (file-seq (io/file "/Users/moe/theseus/state/sessions"))))
      turns (atom [])]
  (doseq [f fs]
    (when-let [d (try (edn/read-string (slurp f)) (catch Exception _ nil))]
      (when (vector? d) (swap! turns into d))))
  (let [all @turns
        fresh (vec (sort-by :turn/started-at-ms (filterv #(some? (:turn/started-at-ms %)) all)))
        win (vec (take-last 200 fresh))
        report (fn [label xs]
                 (let [tr (mapcat :tool/results xs)
                       reqs (mapcat :tool/requests xs)
                       edits (count (filter #{"edit_file" "write_file" "clj_edit"} (map :tool/name reqs)))
                       err (count (filter #(= :error (:status %)) tr))
                       deny (count (filter #(= :denied (:status %)) tr))
                       ok (count (filter #(true? (:turn/ok %)) xs))
                       halt (count (filter #(false? (:turn/ok %)) xs))
                       ph (count (filter #(true? (:turn/progress-halted? %)) xs))]
                   (println label
                            "| turns=" (count xs)
                            "| tool_calls=" (count reqs)
                            "| edits=" edits
                            "| turns_per_edit=" (format "%.3f" (if (pos? edits) (/ (double (count xs)) edits) 0.0))
                            "| tools_per_edit=" (format "%.2f" (if (pos? edits) (/ (double (count tr)) edits) 0.0))
                            "| turn_ok=" ok
                            "| turn_halted=" halt
                            "| progress_halted=" ph
                            "| error=" err "| denied=" deny
                            "| error_denied_pct=" (format "%.2f" (if (pos? (count tr)) (* 100.0 (/ (+ err deny) (double (count tr)))) 0.0)))))]
    (println "EDN_FILES=" (count fs))
    (report "ALL" all) (report "FRESH" fresh) (report "LAST200" win)))
