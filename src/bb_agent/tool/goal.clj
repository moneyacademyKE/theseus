(ns bb-agent.tool.goal
  "launch_goal — the LLM-reachable path into the supervised goal runner.
   handle-tool-request injects the turn's :telegram/send-context as
   :goal/send-context, so an ordinary prompt ('build X') and the /goal
   command land in the same bridge — the SAME bridge: dispatch-spec! is
   shared verbatim (V1a). Authoring is detached (it can take 10-45 honest
   minutes and once parked the whole poll loop from inside a turn), so the
   tool returns the immediate dispatch ack; the outcome reaches the topic
   via the progress message and the outcome queue.

   Task-plane autonomy: a goal is definitionally multi-step, so launching one
   binds a bead before dispatch. That is the deterministic half of the task
   plane — the task exists whether or not the model remembered to make one,
   and it needs no surface and no command."
  (:require [babashka.fs :as fs]
            [bb-agent.beads :as beads]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]))

(def ^:private bead-title-max 80)

(defn- bind-bead!
  "Create and claim a bead for a goal spec. Returns {:id :repo} or nil.

   Bookkeeping must never block the work, so every failure returns nil and the
   goal still launches; the tool result then carries `:bead nil` rather than
   pretending a task was bound. A silent success would be the worse lie.

   Requires a real git root. Session cwd defaults to the data home
   (`~/theseus`), which is not a checkout: binding there would create
   `~/theseus/.beads` and split the store in two — the same divergence that
   showed an empty board on Telegram and the web deck. An automatic path must
   never do that, so it refuses instead of guessing."
  [spec cwd]
  (try
    (let [ws (beads/repo-root (some-> cwd str not-empty))]
      (when (fs/exists? (fs/path ws ".git"))
        (let [headline (-> spec str/trim str/split-lines first str/trim)
              title (if (> (count headline) bead-title-max)
                      (str (subs headline 0 (dec bead-title-max)) "…")
                      headline)
              b (beads/add-bead! ws {:title (if (str/blank? title) "Untitled goal" title)
                                     :description spec
                                     :priority :p1
                                     :labels ["goal"]
                                     :owner "goal-runner"})]
          (beads/claim-bead! ws (:id b) "goal-runner")
          {:id (:id b) :repo ws})))
    (catch Throwable _ nil)))

(defn- launch-goal [args]
  (let [spec (str/trim (str (or (get args "spec") (get args :spec) "")))
        ctx (get args :goal/send-context)]
    (if (str/blank? spec)
      (common/error-result "launch_goal" "spec is required" {:executed? false})
      (try
        ;; Late-bound on purpose: goal-bridge composes core (the authoring
        ;; LLM turn), so requiring it here — below core in the load graph —
        ;; would be a cyclic dependency. Resolving at call time keeps the
        ;; layering honest: tools stay below features, always.
        (let [bead (bind-bead! spec (get args :cwd))
              dispatch (requiring-resolve 'bb-agent.goal-bridge/dispatch-spec!)
              outcome (dispatch spec (:chat-id ctx) (:thread-id ctx))]
          (common/ok-result "launch_goal"
                            {:outcome outcome
                             :bead bead
                             :output (str "goal dispatched"
                                          (when bead (str ", bead " (:id bead) " claimed")))}))
        (catch Exception e
          (common/error-result "launch_goal"
                               (or (ex-message e) (.getName (class e)))
                               {:exception/type (str (class e))}))))))

(def handlers
  {"launch_goal" launch-goal})
