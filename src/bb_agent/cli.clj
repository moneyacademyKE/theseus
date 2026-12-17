(ns bb-agent.cli
  (:require [babashka.fs :as fs]
            [bb-agent.approval :as approval]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.daemon :as daemon]
            [bb-agent.datalog :as datalog]
            [bb-agent.doctor :as doctor]
            [bb-agent.what-changed :as what-changed]
            [bb-agent.memory :as memory]
            [bb-agent.model :as model]
            [bb-agent.repl :as repl]
            [bb-agent.rich :as rich]
            [bb-agent.rsi :as rsi]
            [bb-agent.rsi-learn :as rsi-learn]
            [bb-agent.schedule :as schedule]
            [bb-agent.semantic-memory :as semantic-memory]
            [bb-agent.session :as session]
            [bb-agent.skill :as skill]
            [bb-agent.skill-research :as skill-research]
            [bb-agent.skill-research-github :as skill-research-github]
            [bb-agent.bot-commands :as bot-commands]
            [bb-agent.telegram-lifecycle :as telegram]
            [bb-agent.ui :as ui]
            [bb-agent.usage :as usage]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- usage! [message exit-code]
  (binding [*out* *err*]
    (println message))
  (System/exit exit-code))

(defn resolve-agent-cwd
  "Default CLI `bb agent` :cwd to caller's working directory (`user.dir`) when
   `cfg` has no explicit `:cwd`."
  [cfg]
  (if (and (string? (:cwd cfg)) (not (str/blank? (:cwd cfg))))
    cfg
    (assoc cfg :cwd (System/getProperty "user.dir"))))

(defn- handle-agent-command [args]
  (let [ask? (= "--ask" (first args))
        args (if ask? (rest args) args)
        threaded? (= "--thread" (first args))
        thread-name (when threaded? (second args))
        prompt-args (cond
                      threaded? (drop 2 args)
                      (= "--" (first args)) (rest args)
                      :else args)
        prompt (str/join " " prompt-args)]
    (cond
      (and threaded? (not (and thread-name (re-matches #"[a-z0-9][a-z0-9-]{0,63}" thread-name))))
      (usage! "Thread name must be 1–64 lowercase letters, digits or hyphens, starting with a letter or digit." 2)

      (str/blank? prompt)
      (usage! "Usage: bb agent [--ask] [--thread NAME | --] PROMPT" 2)

      :else
      (try
        (let [base (config/load-config)
              id (when threaded? (str "cli-thread-" thread-name))
              saved-cwd (when id (:cwd (session/load-metadata id)))
              cfg (cond-> (resolve-agent-cwd base)
                    id (assoc :session/id id)
                    saved-cwd (assoc :cwd saved-cwd)
                    ask? (assoc :approval/ask (approval/interactive-approver)))]
          (if (and saved-cwd (not (core/resolve-turn-cwd {} {:cwd saved-cwd})))
            (usage! "Saved thread workspace is unavailable; restore it or choose a new thread." 1)
            (let [turn (core/run-turn! cfg prompt)]
              (println (rich/terminal (rich/final-message (:assistant/final turn)))))))
        (catch Exception e
          (usage! (str "Error: " (ex-message e)) 1))))))

(defn- handle-session-command [args]
  (let [[subcommand & rest-args] args
        cfg (config/load-config)]
    (case subcommand
      "list"
      (doseq [entry (session/list-metadata)]
        (println (pr-str entry)))

      "current"
      (println (pr-str (or (session/load-metadata (:session/id cfg))
                           (session/touch-metadata! (:session/id cfg) cfg))))

      "set-cwd"
      (let [[session-id cwd] rest-args]
        (if (or (str/blank? session-id) (str/blank? cwd))
          (usage! "Usage: bb session set-cwd <session-id> <cwd>" 2)
          (println (pr-str (session/set-cwd! session-id cwd)))))

      (usage! "Usage: bb session list | bb session current | bb session set-cwd <session-id> <cwd>" 2))))

(defn- handle-usage-command [args]
  (let [[subcommand] args]
    (case subcommand
      "report" (println (pr-str (usage/report)))
      (usage! "Usage: bb usage report" 2))))

(defn- handle-memory-command [args]
  (let [[subcommand & rest-args] args
        payload (str/join " " rest-args)]
    (case subcommand
      "add"
      (if (str/blank? payload)
        (usage! "Usage: bb memory add <text>" 2)
        (let [entry (memory/add-memory! payload)]
          (println (:memory/text entry))))

      "search"
      (if (str/blank? payload)
        (usage! "Usage: bb memory search <query>" 2)
        (doseq [entry (memory/search-memories payload 10)]
          (println (:memory/text entry))))

      "curate"
      (let [[id] rest-args]
        (if (str/blank? id)
          (usage! "Usage: bb memory curate <id>" 2)
          (try
            (let [entry (memory/curate-memory! id)]
              (println "Curated:" (:memory/text entry)))
            (catch Exception e
              (usage! (ex-message e) 1)))))

      "index-session"
      (let [[session-id] rest-args]
        (if (str/blank? session-id)
          (usage! "Usage: bb memory index-session <session-id>" 2)
          (if-let [record (semantic-memory/index-session! session-id)]
            (println (:summary record))
            (println "No turns to index for session:" session-id))))

      "semantic-search"
      (if (str/blank? payload)
        (usage! "Usage: bb memory semantic-search <query>" 2)
        (doseq [hit (semantic-memory/semantic-search payload {:top-k 10})]
          (println (format "%.3f" (double (:score hit)))
                   "- [Session" (:session/id hit) "]:"
                   (:summary hit))))

      (usage! "Usage: bb memory add <text> | bb memory search <query> | bb memory curate <id> | bb memory index-session <id> | bb memory semantic-search <query>" 2))))

(defn- handle-skill-command [args]
  (let [[subcommand name & input-parts] args
        cfg (config/load-config)
        skills-dir (fs/path (config/home) "skills")
        skills (skill/discover-skills skills-dir)]
    (case subcommand
      "list"
      (doseq [{:keys [name description]} skills]
        (println (str name " - " description)))

      "run"
      (if (str/blank? name)
        (usage! "Usage: bb skill run <name> [input...]" 2)
        (if-let [selected (first (filter #(= name (:name %)) skills))]
          (let [prompt (try (skill/compose-prompt selected (str/join " " input-parts))
                            (catch clojure.lang.ExceptionInfo e
                              (if (skill/not-ready? e)
                                (usage! (ex-message e) 1)
                                (throw e))))
                turn (core/run-turn! (assoc cfg :session/id (str "skill-" name)) prompt)]
            (println (rich/terminal (rich/final-message (:assistant/final turn)))))
          (usage! (str "Unknown skill: " name) 1)))

      "research"
      (let [query (str/join " " (remove str/blank? (cons name input-parts)))]
        (if (str/blank? query)
          (usage! "Usage: bb skill research <query>" 2)
          (try
            (let [result (skill-research-github/research!
                          (config/home) query
                          {:limit 5 :transport skill-research-github/github-transport})]
              (if (= :ok (:status result))
                (do
                  (doseq [{:keys [proposal-id status]} (:proposals result)]
                    (println (str proposal-id " - " (clojure.core/name status))))
                  (doseq [rejection (:rejections result)]
                    (binding [*out* *err*]
                      (println (pr-str rejection)))))
                (usage! (str "Skill research rejected: " (pr-str (:reasons result))) 1)))
            (catch Exception e
              (usage! (str "Skill research failed: " (ex-message e)) 1)))))

      "promote"
      (if (str/blank? name)
        (usage! "Usage: bb skill promote <proposal-id>" 2)
        (let [result (skill-research/promote! (config/home) name {:approved? true})]
          (if (= :promoted (:status result))
            (println (pr-str result))
            (usage! (str "Skill promotion failed: " (pr-str result)) 1))))

      (usage! "Usage: bb skill list | bb skill run <name> [input...] | bb skill research <query> | bb skill promote <proposal-id>" 2))))

(defn- handle-model-command [args]
  (let [[subcommand & rest-args] args]
    (case subcommand
      "set"
      (let [[session-id provider model-id] rest-args]
        (if (or (str/blank? session-id) (str/blank? provider) (str/blank? model-id))
          (usage! "Usage: bb model set <session-id> <provider> <model>" 2)
          (println (pr-str (model/save-session-model! session-id provider model-id)))))

      "current"
      (let [[session-id] rest-args]
        (if (str/blank? session-id)
          (usage! "Usage: bb model current <session-id>" 2)
          (println (pr-str (or (model/load-session-model session-id)
                              (select-keys (assoc (config/load-config) :session/id session-id)
                                           [:session/id :provider :model]))))))

      (usage! "Usage: bb model set <session-id> <provider> <model> | bb model current <session-id>" 2))))

(defn- print-schedules [entries]
  (doseq [entry entries]
    (println (pr-str entry))))

(defn- handle-schedule-command [args]
  (let [[subcommand & rest-args] args
        cfg (config/load-config)]
    (case subcommand
      "add"
      (let [[schedule-id & prompt-parts] rest-args
            ;; a trailing bare cron expression attaches the 5-field gate;
            ;; quoted prompts can't collide because cron has no spaces
            [cron-expr prompt-parts] (let [last-part (last prompt-parts)
                                           parts (butlast prompt-parts)]
                                       (if (and (seq prompt-parts)
                                                (re-matches #"[\d*\-/]+ [\d*\-/]+ [\d*\-/]+ [\d*\-/]+ [\d*\-/]+" (str last-part)))
                                         [(str last-part) (vec parts)]
                                         [nil (vec prompt-parts)]))
            prompt (str/join " " prompt-parts)]
        (if (or (str/blank? schedule-id) (str/blank? prompt))
          (usage! "Usage: bb schedule add <id> <prompt> [cron]" 2)
          (println (pr-str (schedule/add-schedule! schedule-id prompt cron-expr)))))

      "list"
      (print-schedules (schedule/load-schedules))

      "remove"
      (let [[schedule-id] rest-args]
        (if (str/blank? schedule-id)
          (usage! "Usage: bb schedule remove <id>" 2)
          (print-schedules (schedule/remove-schedule! schedule-id))))

      "run"
      (let [[schedule-id] rest-args]
        (if (str/blank? schedule-id)
          (usage! "Usage: bb schedule run <id>" 2)
          (println (:assistant/final (schedule/run-schedule! cfg schedule-id)))))

      (usage! "Usage: bb schedule add <id> <prompt> | bb schedule list | bb schedule remove <id> | bb schedule run <id>" 2))))

(defn- handle-daemon-command [args]
  (let [[subcommand & rest-args] args]
    (case subcommand
      "start"
      (let [opts (set rest-args)
            value-after (fn [flag]
                          (second (drop-while #(not= flag %) rest-args)))
            once? (contains? opts "--once")
            max-runs (some-> (value-after "--max-runs") parse-long)
            interval-ms (some-> (value-after "--interval-ms") parse-long)
            {:keys [cycles runs]} (daemon/start! {:once? once?
                                                  :max-runs max-runs
                                                  :interval-ms interval-ms})]
        (println (str "daemon-cycles=" cycles " daemon-ran=" runs)))

      (usage! "Usage: bb daemon start [--once] [--max-runs n] [--interval-ms n]" 2))))

(defn- handle-telegram-command [args]
  (let [[subcommand] args]
    (case subcommand
      "poll-once"
      (let [{:keys [updates conflict?]} (telegram/poll-once!)]
        (println (str "telegram-updates=" updates))
        (when conflict?
          (println "telegram-conflict=1 (another getUpdates client is active)")))

      "poll"
      (telegram/poll-loop!)

      "register-commands"
      (let [{:keys [ok? count]} (bot-commands/register-safely!)]
        (println (str "register-commands: ok=" ok? " count=" count)))

      (usage! "Usage: bb telegram poll-once | poll | register-commands" 2))))

(defn- handle-ui-command [args]
  (let [[subcommand] args]
    (case subcommand
      "status" (println (ui/render-status))
      (usage! "Usage: bb ui status" 2))))

(defn- handle-config-command [args]
  (let [[subcommand & rest-args] args]
    (case subcommand
      "doctor"
      (let [deep? (boolean (some #{"--deep"} rest-args))
            checks (doctor/run-checks {:deep? deep?})]
        (doseq [check checks]
          (println (doctor/format-check check)))
        (when (doctor/has-errors? checks)
          (System/exit 1)))

      "apply"
      (let [[candidate-path] rest-args]
        (if (str/blank? candidate-path)
          (usage! "Usage: bb config apply <candidate-file>" 2)
          (try
            (let [candidate (edn/read-string (slurp candidate-path))
                  check (doctor/check-provider-config candidate)]
              (if (= :error (:status check))
                (do (println (doctor/format-check check))
                    (System/exit 1))
                (let [applied (config/write-config! candidate)]
                  (println (str "applied " candidate-path
                                " -> " (:provider applied) "/" (:model applied)
                                " (previous kept in config.last-good.edn)")))))
            (catch Exception e
              (usage! (str "Invalid candidate: " (ex-message e)) 1)))))

      "restore-last-good"
      (try
        (let [cfg (config/restore-last-good!)]
          (println (str "restored config.last-good.edn -> "
                        (:provider cfg) "/" (:model cfg))))
        (catch Exception e
          (usage! (ex-message e) 1)))

      (usage! "Usage: bb config doctor | bb config apply <file> | bb config restore-last-good" 2))))

(defn- handle-rsi-evidence [[activation & extra]]
  (if (or (nil? activation) (seq extra))
    (usage! "Usage: bb rsi evidence <activation-time-ISO-8601>" 2)
    (try
      (println (pr-str (rsi/activation-report activation)))
      (catch clojure.lang.ExceptionInfo e
        (if (:invalid-activation? (ex-data e))
          (usage! (ex-message e) 2)
          (throw e))))))

(defn- handle-rsi-learn [args]
  (let [[sub & args] args]
    (case sub
      "fetch"
      (let [dry-run (boolean (some #{"--dry-run"} args))
            {:keys [digest-path new already-seen preserved unanalyzed
                      seen-coverage id-blind-finds]}
            (rsi-learn/fetch! {:dry-run? dry-run})]
        (println (str "rsi learn fetch: " new " new repo(s)"
                      " (" already-seen " already seen)"
                      (if dry-run " | dry-run — seen ledger untouched" "")
                      (when preserved
                        (str " | earlier digest preserved, not overwritten -> "
                             preserved))
                      (when (seq unanalyzed)
                        (str " | UNANALYZED earlier digest(s) — fetched and "
                             "marked seen, but no -recommendations.md sibling "
                             "exists, so those repos are lost to the lane "
                             "unless this turn reads them: "
                             (str/join ", " (mapv #(fs/file-name (fs/path %))
                                                  unanalyzed))))
                      ;; The denominator beside the gate (2026-11-08): a
                      ;; rename gate can only fire on rows carrying an id, so
                      ;; say how many of its own rows those are, and name any
                      ;; find the ledger could NOT identify. Measured when
                      ;; vicfei/dsh-dot came back renamed as
                      ;; vicfei/deepseek-bot and slipped through as fresh.
                      (when seen-coverage
                        (str " | seen ids: " (:with-id seen-coverage) " of "
                             (:rows seen-coverage) " row(s) can settle a rename, "
                             (:id-blind seen-coverage) " cannot"))
                      (when (seq id-blind-finds)
                        (str " | ID-BLIND find(s) — no seen row could confirm "
                             "these are new, so a rename would be invisible: "
                             (str/join ", " id-blind-finds)))
                      " | digest -> " digest-path)))

      "propose"
      (let [[path] args]
        (if (str/blank? path)
          (usage! "Usage: bb rsi learn propose <recommendations.md>" 2)
          (let [{:keys [added skipped empty]} (rsi-learn/propose! path)
                ;; Ask the gate's coverage directly: propose!'s return carries
                ;; the keys only when the gate was UNARMED, so reading them here
                ;; would print coverage on one branch and silence on the other.
                g (rsi-learn/id-gate-report)]
            (println (if empty
                       (str "rsi learn propose: nothing to propose — the file"
                            " states its own zero (verified, not refused)")
                       (str "rsi learn propose: " added " added, " skipped
                            " skipped"
                            ;; A gate with no input reads as a gate that
                            ;; passed, so say which one this was.
                            (when (map? g)
                              (str " | id-gate: "
                                   (if (:id-gate-armed g) "armed" "UNARMED")
                                   " (" (:repo-blocks g) " repo block(s), "
                                   (:with-id g) " carrying a `- id:` line"
                                   (when-not (:id-gate-armed g)
                                     ", so the rename dedupe cannot fire")
                                   ")"))))))))

      (usage! "Usage: bb rsi learn fetch [--dry-run] | bb rsi learn propose <recommendations.md>" 2))))

(defn- handle-rsi-command [args]
  (let [[subcommand & rest-args] args]
    (case subcommand
      "digest"
      (let [path (rsi/write-digest!)]
        (println (slurp (str path))))

      "analyze"
      (let [analysis (rsi/analyze)]
        (if (:blocked analysis)
          (println (:blocked analysis))
          (do (doseq [op (:opportunities analysis)]
                (println (str "- [" (name (:kind op)) "] " (:detail op)))
                (println (str "  " (:suggestion op))))
              (when (empty? (:opportunities analysis))
                (println "no opportunities crossed a threshold — nearest signals: `bb rsi cycle`")))))

      "propose"
      (let [result (rsi/propose!)]
        (if (:blocked result)
          (println (:blocked result))
          (println (str "added " (:added result) " proposal(s), skipped " (:skipped result)))))

      "evidence" (handle-rsi-evidence rest-args)

      "track-fix"
      (let [[id deployed-at & extra] rest-args]
        (when (or (nil? deployed-at) (seq extra))
          (usage! "Usage: bb rsi track-fix <id> <activation-time-ISO-8601>" 2))
        (try
          (rsi/track-fix! id deployed-at)
          (println (str "rsi: tracking " id "; the next daily cycle after 24 hours will report the evidence"))
          (catch Exception e
            (usage! (ex-message e) 1))))

      "cycle"
      (let [dry-run (boolean (some #{"--dry-run"} rest-args))
            result (rsi/cycle! {:propose? (not dry-run)})
            digest-info (when-let [path (:digest-path result)] (str " | digest -> " path))]
        (doseq [line (:evidence-lines result)] (println line))
        (if (:blocked result)
          (println (str "rsi cycle: " (:blocked result) digest-info
                        (when dry-run " | dry-run — no files written")))
          (do (println (str "rsi cycle: " (:events result) " events"
                            digest-info
                            " | " (:opportunities result) " opportunity(ies)"
                            (if dry-run
                              " | dry-run — no files written"
                              (str " | " (:added result) " added, " (:skipped result) " skipped"))))
              (when-let [tools (seq (:tools result))]
                (println "| tool | calls | ok | fail | denied |")
                (println "|---|---|---|---|---|")
                (doseq [[t s] (sort-by key tools)]
                  (println (format "| %s | %s | %s | %s | %s |"
                                   t (:calls s) (:ok s) (:fail s) (:denied s)))))
              (doseq [{:keys [provider fail-rate fallback-rate]}
                      (take 2 (:nearest-signals result))]
                (println (format "  nearest: %s — fail %.0f%%, fallback %.0f%% (flags at %.0f%%)"
                                 provider (* 100.0 fail-rate) (* 100.0 fallback-rate)
                                 (* 100.0 rsi/flag-rate)))))))

      "learn" (handle-rsi-learn rest-args)

      (usage! "Usage: bb rsi digest | bb rsi analyze | bb rsi propose | bb rsi cycle [--dry-run] | bb rsi evidence <activation-time-ISO-8601> | bb rsi track-fix <id> <activation-time-ISO-8601> | bb rsi learn fetch|propose [--dry-run]" 2))))


(defn- handle-datalog-command [args]
  (let [q-str (str/join " " args)]
    (if (str/blank? q-str)
      (usage! "Usage: bb datalog <edn-query|schema>" 2)
      (let [res (datalog/run-query-tool! {:query q-str})]
        (if (= :ok (:status res))
          (println (pr-str (or (:result res) (select-keys res [:schema :attributes :predicates]))))
          (usage! (or (:error/message res) "datalog query failed") 1))))))

(defn- handle-repl-command [args]
  (let [code (str/join " " args)]
    (if (str/blank? code)
      (usage! "Usage: bb repl <clojure-expr>" 2)
      (let [res (repl/eval-code! {:code code :cwd (System/getProperty "user.dir")})]
        (if (:ok? res)
          (do
            (when (not (str/blank? (:stdout res)))
              (print (:stdout res))
              (when-not (str/ends-with? (:stdout res) "\n") (println)))
            (println (:value res)))
          (usage! (or (:error res) "repl eval failed") 1))))))

(defn -main [& args]
  (let [[command & rest-args] (if (= 1 (count args))
                                (let [only (first args)]
                                  (if (sequential? only) only args))
                                args)]
    (case command
      "memory" (handle-memory-command rest-args)
      "datalog" (handle-datalog-command rest-args)
      "repl" (handle-repl-command rest-args)
      "session" (handle-session-command rest-args)
      "skill" (handle-skill-command rest-args)
      "usage" (handle-usage-command rest-args)
      "model" (handle-model-command rest-args)
      "config" (handle-config-command rest-args)
      "rsi" (handle-rsi-command rest-args)
      "doctor" (handle-config-command (cons "doctor" rest-args))
      "what-changed" (println (what-changed/current))
      "schedule" (handle-schedule-command rest-args)
      "daemon" (handle-daemon-command rest-args)
      "telegram" (handle-telegram-command rest-args)
      "ui" (handle-ui-command rest-args)
      "acp" (apply (requiring-resolve 'bb-agent.acp/-main) rest-args)
      (handle-agent-command (if command (cons command rest-args) [])))))
