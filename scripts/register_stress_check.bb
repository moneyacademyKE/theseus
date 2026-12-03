#!/usr/bin/env bb
;; register_stress_check.bb — one-shot registration of the morning macro
;; stress check into state/schedules.edn. Idempotent: replaces the entry with
;; the same :schedule/id, leaves every other schedule untouched.
(require '[babashka.fs :as fs]
         '[clojure.edn :as edn]
         '[clojure.pprint :as pp])

(def file "/Users/moe/theseus/state/schedules.edn")

(def entry
  {:schedule/id "macro-stress-daily"
   :schedule/command "/Users/moe/.local/bin/bb stress"
   :cwd "/Users/moe/theseus/theseus"
   :schedule/cron "15 8 * * 1-5"            ; weekdays 08:15 EAT (daemon zone)
   :schedule/deliver-to {:chat-id -1004253270604 :thread-id 22}
   ;; silence is the product: no tripped wire, no message
   :schedule/deliver-on-success false})

(let [existing (edn/read-string (slurp file))
      updated (conj (vec (remove #(= (:schedule/id entry) (:schedule/id %)) existing))
                    entry)
      tmp (str file ".tmp")]
  (spit tmp (with-out-str (pp/pprint updated)))
  (fs/move tmp file {:replace-existing true})
  (println "registered:" (:schedule/id entry) (:schedule/cron entry)
           "->" (pr-str (:schedule/deliver-to entry)))
  (println "total schedules:" (count updated)))
