(ns bb-agent.modes
  "Multi-mode agent personas, read-only tool fencing & complexity/budget-aware
   role model router (v1.14.0).

   Inspired by Roo Code Modes, Aider Architect Mode & Oh-My-OpenCode:
   7 built-in modes (:architect, :code, :debug, :review, :research, :ask, :ops)
   plus custom modes from <home>/modes.edn, persisted per session."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(def ^:private mutating-tools
  #{"write_file" "edit_file" "clj_edit" "shell" "repl_eval" "spawn_subagent"})

(def builtin-modes
  {:architect {:label "Architect"
               :read-only? true
               :tier :reasoning
               :reasoning-effort :high
               :max-rounds 30
               :next-mode :code
               :allowed-tools #{"read_file" "search" "list_files" "git_status" "git_diff" "git_log" "repo_map" "query_graph" "plan"}
               :overlay "Mode: Architect — Hammock-Driven Development & Design in Practice: state problem, glossary, non-goals, and trade-off matrix before editing."}
   :code {:label "Code"
          :read-only? false
          :tier :balanced
          :reasoning-effort :medium
          :max-rounds 72
          :next-mode :review
          :allowed-tools nil
          :overlay "Mode: Code — REPL-driven Red/Green TDD: probe/test live via repl_eval (aim small, miss small), edit Clojure structurally via clj_edit, and verify full gates bare."}
   :debug {:label "Debug"
           :read-only? false
           :tier :reasoning
           :reasoning-effort :high
           :max-rounds 48
           :next-mode :review
           :allowed-tools nil
           :overlay "Mode: Debug — Scientific Method: state steps/expected/actual, bisect hypothesis space one variable at a time via repl_eval (inspect/taps/last-error), and prove the fix as the final experiment."}
   :review {:label "Review"
            :read-only? true
            :tier :reasoning
            :reasoning-effort :high
            :max-rounds 24
            :next-mode :code
            :allowed-tools #{"read_file" "search" "list_files" "git_status" "git_diff" "git_log" "repo_map" "query_graph"}
            :overlay "Mode: Review — audit diffs for simplicity, Spec-ulation (accretive vs breaking changes), security, anti-slop, and edge cases; never mutate."}
   :research {:label "Research"
              :read-only? true
              :tier :balanced
              :reasoning-effort :medium
              :max-rounds 30
              :next-mode :architect
              :allowed-tools #{"read_file" "search" "list_files" "git_diff" "git_log" "web_search" "browser_read" "repo_map" "query_graph"}
              :overlay "Mode: Research — gather cited primary facts across repo and web without mutating files."}
   :ask {:label "Ask"
         :read-only? true
         :tier :fast
         :reasoning-effort :low
         :max-rounds 12
         :next-mode :code
         :allowed-tools #{"read_file" "search" "list_files" "repo_map" "query_graph"}
         :overlay "Mode: Ask — answer concisely from verified context in plain language."}
   :ops {:label "Ops"
         :read-only? false
         :tier :balanced
         :reasoning-effort :medium
         :max-rounds 36
         :next-mode :review
         :allowed-tools nil
         :overlay "Mode: Ops — inspect live health, queues, beads, orchestrator runs, and daemons safely."}})

(defn- custom-modes-path [] (str (fs/path (config/home) "modes.edn")))
(defn- session-modes-path [] (str (fs/path (config/home) "state" "session-modes.edn")))
(defn- session-modes-lock [] (str (fs/path (config/home) "state" ".session-modes.lock")))

(defn load-custom-modes []
  (let [d (aio/read-edn-safe (custom-modes-path) {})]
    (if (map? d) d {})))

(defn all-modes []
  (merge builtin-modes (load-custom-modes)))

(def mode-aliases
  "Read-only and compatibility mode aliases (e.g. subagent :plan -> :architect)
   so unknown-looking legacy keys never silently fall back to read-write :code."
  {:plan :architect})

(defn resolve-mode [mode-k]
  (let [raw-k (if (keyword? mode-k) mode-k (keyword (str/lower-case (str (or mode-k "code")))))
        m (all-modes)
        k (if (contains? m raw-k) raw-k (get mode-aliases raw-k raw-k))]
    (assoc (get m k (:code builtin-modes)) :id (if (contains? m k) k :code))))

(defn get-session-mode
  "Return the active keyword mode for `session-id` (default :code)."
  [session-id]
  (let [data (aio/read-edn-safe (session-modes-path) {})]
    (keyword (or (get data (str session-id)) :code))))

(defn set-session-mode!
  "Persist the active mode for `session-id` cleanly."
  [session-id mode-k]
  (let [{:keys [id] :as spec} (resolve-mode mode-k)]
    (fs/create-dirs (fs/path (config/home) "state"))
    (aio/with-file-lock (session-modes-lock)
      (fn []
        (let [cur (let [d (aio/read-edn-safe (session-modes-path) {})] (if (map? d) d {}))]
          (aio/write-private-file! (session-modes-path)
                                   (pr-str (assoc cur (str session-id) id))))))
    spec))

(defn suggest-next-mode [mode-k]
  (:next-mode (resolve-mode mode-k)))

;; ── Tool Fencing ─────────────────────────────────────────────────────────────

(defn tool-allowed?
  "True when `tool-name` is permitted under `mode-k`."
  [mode-k tool-name]
  (let [{:keys [read-only? allowed-tools]} (resolve-mode mode-k)
        tname (str tool-name)]
    (cond
      (and read-only? (contains? mutating-tools tname)) false
      (some? allowed-tools) (contains? (set allowed-tools) tname)
      :else true)))

(defn filter-tools-for-mode
  "Filter advertised tool schemas according to `mode-k`."
  [mode-k definitions]
  (filterv #(tool-allowed? mode-k (get-in % [:function :name])) definitions))

;; ── Complexity & Budget-Aware Model Router ───────────────────────────────────

(defn prompt-complexity
  "Score prompt complexity -> :low | :medium | :high."
  [prompt]
  (let [p (str/lower-case (str (or prompt "")))
        words (count (remove str/blank? (str/split p #"\s+")))]
    (cond
      (or (re-find #"\b(?:architecture|refactor|distributed|consensus|security|race|concurrency|migration|multi-file)\b" p)
          (>= words 45))
      :high
      (<= words 6) :low
      :else :medium)))

(defn- provider-from-model [model-str default-p]
  (if (and (string? model-str) (str/includes? model-str "/"))
    (keyword (first (str/split model-str #"/" 2)))
    default-p))

(defn route-model
  "Select {:model :provider :tier :route/reason} respecting mode, prompt complexity,
   image attachments, budget pressure, and open circuit-breakers."
  [cfg {:keys [mode prompt has-images? spend-ratio open-providers]
        :or {spend-ratio 0.0 open-providers #{}}}]
  (let [{:keys [tier]} (resolve-mode mode)
        cx (prompt-complexity prompt)
        desired-tier (cond
                       has-images? :vision
                       (>= (double spend-ratio) 0.8) :balanced
                       (= :high cx) :reasoning
                       (= :low cx) :fast
                       :else (or tier :balanced))
        tiers (:models-by-tier cfg)
        candidates (case desired-tier
                     :vision [(:vision tiers) (:vision-model cfg) (:model cfg)]
                     :reasoning [(:reasoning tiers) (:balanced tiers) (:model cfg)]
                     :fast [(:fast tiers) (:balanced tiers) (:model cfg)]
                     [(:balanced tiers) (:model cfg) (:fast tiers)])
        chosen (or (some (fn [m]
                           (when m
                             (let [prov (provider-from-model m (:provider cfg))]
                               (when-not (contains? (set open-providers) prov)
                                 m))))
                         candidates)
                   (some identity candidates)
                   (:model cfg))
        prov (provider-from-model chosen (:provider cfg))]
    {:model chosen
     :provider prov
     :tier desired-tier
     :complexity cx
     :route/reason (str "tier=" (name desired-tier)
                        ",cx=" (name cx)
                        (when (>= (double spend-ratio) 0.8) ",budget-downgrade")
                        (when (seq open-providers) ",cb-avoid"))}))

(defn apply-mode-to-cfg
  "Decorate run-turn config with session mode overlay, max-rounds, reasoning-effort, and routed model."
  [cfg prompt]
  (let [sid (:session/id cfg)
        active (or (:mode cfg) (:mode/active cfg) (when sid (get-session-mode sid)) :code)
        spec (resolve-mode active)
        routed (route-model cfg {:mode active
                                 :prompt prompt
                                 :has-images? (boolean (seq (:user/images cfg)))})]
    (cond-> (assoc cfg
                   :mode (:id spec)
                   :mode/active (:id spec)
                   :mode/overlay (:overlay spec)
                   :reasoning-effort (or (:reasoning-effort cfg) (:reasoning-effort spec))
                   :max-tool-rounds (or (:max-tool-rounds cfg) (:max-rounds spec)))
      (:model routed) (assoc :model (:model routed)))))

(defn format-modes-list
  "Format available modes marking the active mode for `session-id`."
  [session-id]
  (let [cur (get-session-mode session-id)
        ms (all-modes)]
    (str "🎭 Modes (active: `" (name cur) "`):\n"
         (str/join "\n"
                   (map (fn [[k {:keys [label read-only? tier]}]]
                          (str "• `" (name k) "` — " label
                               (when read-only? " [read-only]")
                               (when tier (str " (" (name tier) ")"))
                               (when (= k cur) " ← active")))
                        (sort-by (comp name key) ms))))))
