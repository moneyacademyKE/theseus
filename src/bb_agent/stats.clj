(ns bb-agent.stats
  "Operational stats from ledgers that already exist on disk (audit F5).
   No new infra, no daemon: reads usage events and the outbox, and returns
   one plain map. `bb stats` prints it."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.usage :as usage]
            [clojure.string :as str]))

(defn- outbox-dir []
  (fs/path (config/home) "state" "outbox"))

(defn outbox-summary []
  (let [root (outbox-dir)
        pending (if (fs/exists? root) (count (fs/glob (str root) "*.edn")) 0)
        dead-root (fs/path root "dead")
        dead (if (fs/exists? dead-root) (count (fs/glob (str dead-root) "*.edn")) 0)]
    {:outbox/pending pending :outbox/dead dead}))

(defn summary []
  {:usage (usage/report)
   :outbox (outbox-summary)})

(defn print-summary!
  "Human one-screen rendering of `summary`. Returns nil."
  []
  (let [{:keys [usage outbox]} (summary)]
    (println "== Theseus stats ==")
    (println (str "home:       " (config/home)))
    ;; The dollar figure names its own coverage. Before 2026-11-03 this printed
    ;; `$0.0000 est` for 34.5M tokens across 773 events whose provider has no
    ;; catalog entry — 773 zeros summed into a confident number. Now an unpriced
    ;; ledger says `unpriced` and names the providers; a partly priced one says
    ;; how much of it is priced. Report only, exit 0: a measurement with a named
    ;; evidence class, not a gate.
    (println (format "usage:      %d events, %d tokens, %s"
                     (:usage/events usage) (:tokens/total usage)
                     (let [est (:cost/estimate-usd usage)
                           unpriced (or (:cost/unpriced-events usage) 0)]
                       (cond
                         (nil? est)
                         (str "unpriced — no catalog entry for "
                              (if (seq (:cost/unpriced-providers usage))
                                (str/join ", " (:cost/unpriced-providers usage))
                                "any provider")
                              " (not $0: the cost is unknown)")

                         (zero? unpriced)
                         (format "$%.4f est" est)

                         :else
                         (format "$%.4f est over %d priced event(s); %d unpriced (%s)"
                                 est (:cost/priced-events usage) unpriced
                                 (str/join ", " (:cost/unpriced-providers usage)))))))
    (println (format "outbox:     %d pending, %d dead-lettered"
                     (:outbox/pending outbox) (:outbox/dead outbox)))))
