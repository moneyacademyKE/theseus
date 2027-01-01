(ns bb-agent.pass-veto
  "Fresh-context PASS/VETO briefs that can actually refuse (bd-a1d3).

   The shape is lifted from blood-craft-anything's council.blood: a delegation
   brief carries explicit veto_conditions (council.blood:22) and the reviewer
   returns a verdict with exact file/line/command evidence (council.blood:181),
   judged without the author's reasoning in front of them. Theseus already had
   isolated subagents and archetypes; what was missing is the part where the
   review can say NO and the commit path has to listen.

   Nothing here calls a model. This namespace builds the brief, parses the
   reply, and turns the verdict into a gate result; the reviewer is whatever
   fresh context the caller spawns (spawn_subagent, a human, a different
   daemon). That ordering is deliberate: a gate whose verdict depends on a
   live model is not deterministic, so the deterministic part is the contract
   and the parsing, and an unreadable verdict fails closed rather than open."
  (:require [clojure.string :as str]))

(def verdict-token-re #"(?im)^\s*(?:verdict|decision|answer)\s*[:=]?\s*(PASS|VETO)\b")

(def file-line-re #"([\w./\-]+\.(?:clj|cljc|cljs|bb|edn|md|blood))[:#](\d+)")

(def command-re #"(?im)^\s*(?:\$ )?((?:bb|git|rg|grep|clj-kondo|ls|cat|bb -e)\b[^\r\n]*)$")

(def default-veto-conditions
  ["the change is not covered by a test that was shown RED against the unfixed code"
   "a *_test.clj file exists that no runner names, or a runner name has no file behind it"
   "a suite is registered twice in test/bb_agent/unit_runner.clj"
   "the commit stages files outside the stated concern"
   "a claim in the message or witness is contradicted by the tree it cites"])

(defn brief
  "The delegation capsule. Carries :veto-conditions explicitly and instructs the
   reviewer to judge the artifact alone, without the author's reasoning, and to
   answer in the one parseable format. Pure over its args."
  [{:keys [task veto-conditions checks evidence-required]}]
  (let [vs (or (seq veto-conditions) default-veto-conditions)
        cs (seq checks)
        ev (or evidence-required 1)]
    {:task (str task)
     :veto-conditions (vec vs)
     :checks (vec cs)
     :evidence-minimum (long ev)
     :isolation "judge the artifact alone; the author's reasoning is withheld on purpose"
     :format "VERDICT: PASS | VERDICT: VETO"
     :prompt
     (str
       "You are a fresh-context reviewer. You were not the author and you do not"
       " have the author's reasoning; judge only what is on disk.\n\n"
       "ISOLATION: judge the artifact alone; the author's reasoning is withheld on purpose.\n\n"
       "TASK\n" (str task) "\n\n"
       "VETO CONDITIONS - if ANY of these hold, the verdict is VETO:\n"
       (str/join "\n" (mapv (fn [c] (str "- " c)) vs)) "\n\n"
       (when cs
         (str "CHECKS TO RUN YOURSELF (do not trust the report):\n"
              (str/join "\n" (mapv (fn [c] (str "- " c)) cs)) "\n\n"))
       "ANSWER in exactly this shape, nothing else (VERDICT: PASS | VERDICT: VETO):\n"
       "VERDICT: PASS\n"
       "EVIDENCE: <file:line> or <command> -> <what it returned>\n\n"
       "At least " (str ev) " evidence line(s). Every VETO needs the file and line,"
       " or the command and its output, that proves the veto condition held."
       " A verdict with no evidence is not a verdict.")}))

(defn evidence-lines
  "Reviewer-supplied evidence, one entry per file:line citation or command
   found in the reply, as {:file :line} or {:command}."
  [text]
  (let [ls (str/split-lines (str text))]
    (mapcat
      (fn [line]
        (if-let [m (re-find file-line-re line)]
          [{:file (nth m 1) :line (parse-long (nth m 2)) :raw line}]
          (if-let [c (re-find command-re line)]
            [{:command (str/trim (nth c 1)) :raw line}]
            [])))
      ls)))

(defn parse-verdict
  "Read a reviewer reply into {:verdict :pass|:veto|:unreadable :evidence [...]}.
   The token must appear on its own line as verdict: PASS/VETO; anything else is
   :unreadable so the caller fails closed instead of shipping on a shrug."
  [text]
  (let [s (str text)
        m (re-find verdict-token-re s)]
    (cond
      (nil? m) {:verdict :unreadable :evidence [] :detail "no parseable VERDICT: PASS|VETO line"}
      :else
      (let [tok (str/upper-case (second m))]
        {:verdict (if (= "VETO" tok) :veto :pass)
         :evidence (evidence-lines s)
         :detail (str "reviewer returned " tok)}))))

(defn veto-gate
  "Turn a parsed review verdict into a commit-gate result. A VETO blocks; so
   does an unreadable verdict, because a gate that passes on silence is a
   gate that can be bypassed by saying nothing."
  [parsed]
  (case (:verdict parsed)
    :pass (if (seq (:evidence parsed))
            {:gate :review :verdict :pass :detail (:detail parsed) :evidence (:evidence parsed)}
            {:gate :review :verdict :veto
             :detail "PASS with no file/line/command evidence; an unevidenced PASS is a shrug"
             :evidence []})
    :veto {:gate :review :verdict :veto
           :detail (str "fresh-context review VETOed the commit"
                        (when-let [d (:reason parsed)] (str ": " d)))
           :evidence (vec (:evidence parsed))}
    {:gate :review :verdict :veto
     :detail (str "review verdict unreadable: " (:detail parsed))
     :evidence []}))

(defn -main
  "Print a brief for a task, for pasting into a fresh context. Usage:
   bb pass-veto <one-line task>"
  [& args]
  (let [b (brief {:task (str/join " " (mapv str args))})]
    (println (:prompt b))
    (System/exit 0)))
