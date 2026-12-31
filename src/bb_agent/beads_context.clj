(ns bb-agent.beads-context
  "The harness-written `## TASK PLANE (harness)` block.

   Split out of autonomy-wiring when that file crossed the 500-LOC ceiling. The
   seam is real rather than arithmetic: this namespace answers one question —
   what does the working repo's beads store say right now — while
   autonomy-wiring owns the rest of a turn's enrichment (mode, rules, episodic
   recall). Keeping them together meant the queue logic had to be edited
   whenever the enrichment list changed, and the reverse."
  (:require [babashka.fs :as fs]
            [bb-agent.beads :as beads]
            [clojure.string :as str]))

(def ^:private block-max 5)
(def ^:private title-max 60)

(defn- log-err [ctx ^Throwable t]
  (binding [*out* *err*]
    (println (str "[beads-context:" ctx "] " (.getMessage t)))))

(defn- brief-bead [b]
  (let [t (str (:title b))
        t (if (> (count t) title-max)
            (str (subs t 0 (dec title-max)) "…")
            t)]
    (str (:id b) " " t)))

(def plane-rule
  "The task-plane sentence the harness injects on every turn, naming both
   planes. Public so the guard test compares the whole clause instead of
   guessing at fragments."
  (str "Two planes, both always on. `beads` is durable repo work: bind "
       "non-trivial tasks before the first write (add → claim → complete "
       "with a witness). `plan` is this turn's execution: init steps for "
       "multi-step work and it renders a live Telegram checklist card, gates "
       "completion, and resumes after a restart. Trivial lookups need neither."))

(defn task-plane-block
  "Compact `## TASK PLANE (harness)` block when the working repo holds a beads
   store; nil otherwise, so a repo with no store pays nothing.

   This is the autonomy seam: the queue is in front of the model on every turn,
   so knowing what is ready needs no tool call and no user command, and the
   block rides the same `:extra-system` slot on Telegram, the web deck, the CLI
   and ACP. Deterministic by design — it does not depend on the model
   remembering a rule, only on the store existing.

   It names BOTH planes on purpose. Naming only beads was the defect: this
   block is the one task-plane text a turn is guaranteed to see, and it
   described a one-plane world, so `plan` — and with it the live Telegram
   checklist card, the completion gate and post-restart resume — never got
   invoked.

   Gated on an explicit `cwd` so a caller without one (most tests) cannot pick
   up the ambient repo's store; production turns always carry it, because
   session metadata defaults `:cwd` to the data home."
  [cwd]
  (when-not (str/blank? (str cwd))
    (try
      (let [root (beads/repo-root (str cwd))
            store (fs/path root ".beads" "tasks.edn")]
        (when (and (fs/exists? (fs/path (str cwd) ".beads" "tasks.edn"))
                   (fs/exists? store))
          (let [ws (str root)
                in-progress (beads/list-beads ws {:status :in-progress})
                ready (beads/ready-queue ws)]
            (str "## TASK PLANE (harness)\n"
                 "Store: " store "\n"
                 (when (seq in-progress)
                   (str "In progress: "
                        (str/join "; " (map brief-bead (take block-max in-progress)))
                        "\n"))
                 "Ready: " (count ready)
                 (when (seq ready)
                   (str " — " (str/join "; " (map brief-bead (take block-max ready)))))
                 "\n"
                 plane-rule))))
      (catch Throwable t (log-err "task-plane-block" t) nil))))
