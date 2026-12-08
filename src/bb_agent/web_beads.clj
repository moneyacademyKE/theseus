(ns bb-agent.web-beads
  "The deck's beads surface: `GET /api/beads` and `POST /api/beads`.

  Split out of web-routes 2026-12-08: beads now has four surfaces (CLI, agent
  tool, Telegram, deck) and earned its own namespace. This file owns argv
  translation and nothing else — the verbs themselves live in bb-agent.beads and
  the parser in bb-agent.beads-cli, so a verb added there is reachable here
  without a new case."
  (:require [bb-agent.beads :as beads]
            [bb-agent.beads-cli :as beads-cli]
            [bb-agent.web-http :as http]
            [clojure.string :as str]))

(defn handle-beads-list
  "GET /api/beads — list git-native beads DAG + ready queue.

   Resolves the store through beads/repo-root, the same rule the CLI, the
   `beads` tool and Telegram use. config/home is the data home (~/theseus),
   which is not a checkout: resolving there served an empty board while
   `bb beads` showed the real one."
  [req]
  (http/guarded req (fn []
                      (let [ws (beads/repo-root)]
                        {:root ws
                         :beads (beads/list-beads ws)
                         :ready (mapv :id (beads/ready-queue ws))}))))

(def ^:private beads-cli-actions
  "Web action -> CLI argv. The deck is a pipe into `bb beads`, not a second
   verb table: every verb the CLI grows is reachable here without a new case.
   add/done stay as shims so the existing kanban JS keeps its shape."
  {"add"      (fn [p] (cond-> ["add" (str (or (:title p) "Untitled"))]
                        (:priority p) (conj "--priority" (str (:priority p)))
                        (:epic p) (conj "--epic" (str (:epic p)))
                        (:owner p) (conj "--owner" (str (:owner p)))
                        (:desc p) (conj "--desc" (str (:desc p)))))
   "done"     (fn [p] (cond-> ["complete" (str (:id p))]
                        (:witness p) (conj "--witness" (str (:witness p)))))
   "complete" (fn [p] (cond-> ["complete" (str (:id p))]
                        (:witness p) (conj "--witness" (str (:witness p)))))
   "claim"    (fn [p] ["claim" (str (:id p)) (str (or (:worker p) "web"))])
   "renew"    (fn [p] ["renew" (str (:id p)) (str (or (:worker p) "web"))])
   "reclaim"  (constantly ["reclaim"])
   "dep"      (fn [p] ["dep" (str (:id p)) (str (:dep p))])
   "show"     (fn [p] ["show" (str (:id p))])
   "list"     (constantly ["list"])
   "ready"    (constantly ["ready"])
   "blocked"  (constantly ["blocked"])
   "waves"    (constantly ["waves"])
   "board"    (constantly ["board"])})

(defn- run-beads-cli
  "Run one CLI invocation in-process and capture what it printed. The CLI
   returns an exit code instead of calling System/exit precisely so a caller
   like this can drive it without a subprocess. Backticks are stripped: the CLI
   renders for Telegram markdown, and the deck shows the text verbatim."
  [argv]
  (let [out (java.io.StringWriter.)
        code (binding [*out* out] (beads-cli/run (vec argv)))]
    {:ok (zero? code)
     :exit code
     :output (str/replace (str/trim (str out)) "`" "")}))

(defn handle-beads-action
  "POST /api/beads {action, ...} — owner-only bead mutations.

   Actions are the CLI's verbs; {action:'cli', argv:[...]} passes argv through
   untouched. A refused verb returns ok=false with the CLI's message instead of
   a 500: a typo should read as a typo, not as a server fault."
  [req]
  (http/guarded-owner
   req
   (fn []
     (let [p (http/parse-json-body req)
           act (str (:action p))
           root (beads/repo-root)
           argv (if (= act "cli")
                  (mapv str (or (:argv p) []))
                  (when-let [build (get beads-cli-actions act)]
                    (build p)))]
       (when-not (seq argv)
         (throw (ex-info (str "invalid bead action " (pr-str act)) {:status 400})))
       (assoc (run-beads-cli (concat ["--repo" root] argv)) :root root)))))
