(ns bb-agent.call-memo
  "Turn-scoped memo for expensive tool calls (v2.127.0, issue #58).

   A `run_workflow` script re-run with identical arguments inside one turn
   produces the same result unless the world changed. The tool loop already
   knows this for cheap reads (`cacheable-read-tools` in `bb-agent.core`), but
   not for the tool that carries most of the traffic: `run_workflow` had no
   memo, so an identical script could be re-executed dozens of times per turn
   while the agent re-derived state it already proved.

   This namespace holds the prior receipt and hands it back.

   Invalidation is a world-epoch counter, bumped by any successful file
   mutation:
     - a direct edit tool (edit_file, write_file, clj_edit, hashline_edit,
       patch_file, apply_patch)
     - a workflow whose inner calls wrote a file

   A memoized workflow that itself wrote bumps the epoch when it is recorded,
   so its own receipt stays replayable: the second run of a writing script
   hands back its receipt instead of applying the write twice (the
   double-apply hazard). A re-run after any OTHER edit sees a bumped epoch
   and is allowed to execute again.

   The tracker is a plain map held in an atom by the turn loop, so it dies
   with the turn and leaves no state behind.")

(def ^:private mutating-tools
  #{"edit_file" "write_file" "clj_edit" "hashline_edit" "patch_file" "apply_patch"})

(def ^:private memoizable-tools
  #{"run_workflow"})

(def ^:private max-memo-entries 64)

(defn new-tracker
  "A fresh, empty memo tracker."
  []
  {:epoch 0
   :memo {}
   :order []})

(defn memoizable?
  "True when this tool's result is worth replaying instead of re-executing."
  [tool-name]
  (contains? memoizable-tools (str tool-name)))

(defn mutating-call?
  "True when the executed call could have changed files on disk.

   Direct edit tools mutate by definition. A workflow mutates when any of its
   inner calls was an edit tool."
  [tool-name result]
  (let [tname (str tool-name)]
    (or (contains? mutating-tools tname)
        (boolean (some (fn [ic]
                          (contains? mutating-tools (str (:tool/name ic))))
                        (:workflow/inner-calls result))))))

(defn- memoize-entry
  "Store `result` under `k` with the epoch it was produced at, evicting the
   oldest entry past the cap."
  [tracker k result]
  (let [entry {:result result :epoch (long (:epoch tracker))}
        memo' (assoc (:memo tracker) k entry)
        order' (conj (vec (remove #{k} (:order tracker))) k)
        overflow? (> (count order') max-memo-entries)
        order (if overflow?
                (subvec order' (- (count order') max-memo-entries))
                order')
        memo (if overflow? (select-keys memo' (set order)) memo')]
    (assoc tracker :memo memo :order order)))

(defn bump
  "Advance the world epoch: the files on disk may now differ."
  [tracker]
  (update tracker :epoch inc))

(defn replay
  "Return the memoized result for `k` when nothing changed since it ran,
   else nil. `k` is the caller's canonical [tool-name args] key."
  [tracker tool-name k]
  (when (memoizable? tool-name)
    (let [entry (get (:memo tracker) k)]
      (when (and entry (= (long (:epoch tracker)) (long (:epoch entry))))
        (:result entry)))))

(defn note-call!
  "Record the outcome of an executed call.

   Bumps the world epoch when the call mutated files, then memoizes the
   receipt for memoizable tools that succeeded. Failed calls are not
   memoized: a retry after a fix must be allowed."
  [tracker tool-name k result]
  (let [t1 (if (and (= :ok (:status result))
                    (mutating-call? tool-name result))
             (bump tracker)
             tracker)]
    (if (and (= :ok (:status result))
             (memoizable? tool-name))
      (memoize-entry t1 k result)
      t1)))

(defn replayed-result
  "The memoized receipt, annotated so the model knows it is a replay and
   what to do with it."
  [tool-name result]
  (assoc result
         :cached? true
         :memo/replayed true
         :loop-guard :repeat-cached
         :loop-guard/message
         (str "⚠️ Memo: `" tool-name "` already ran with these exact arguments in this "
              "turn and nothing has changed since. Its result is reproduced below — "
              "do not run it again. Cite this receipt (commit, tag, test count) as the "
              "proof instead of re-verifying it.")))
